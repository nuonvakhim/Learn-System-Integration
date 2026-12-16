package com.example.systemintegration.notification;

import com.example.systemintegration.notification.Mailpit.Email;
import com.example.systemintegration.notification.flow.IdempotencyStore;
import com.example.systemintegration.notification.flow.RabbitConfig;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.integration.graph.IntegrationGraphServer;
import org.springframework.integration.graph.IntegrationNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 6: the notification flow, end to end inside one service. Events go in as raw JSON on RabbitMQ (as
 * order-service would publish them); we look at what comes out: emails in Mailpit, HTTP calls to the fake SMS
 * gateway, messages in the DLQ.
 */
@SpringBootTest(properties = "management.endpoints.web.exposure.include=health,integrationgraph")
@Import(TestcontainersConfiguration.class)
class NotificationFlowIntegrationTest {

    private static final AtomicLong ORDER_IDS = new AtomicLong(1_000);

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    Mailpit mailpit;

    @Autowired
    FakeSmsGateway smsGateway;

    @Autowired
    CustomerDirectory customerDirectory;

    @Autowired
    IntegrationGraphServer integrationGraph;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    IdempotencyStore idempotencyStore;

    @Autowired
    Tracer tracer;

    @BeforeEach
    void setUp() {
        smsGateway.reset();
    }

    @Test
    void confirmedOrder_emailsTheCustomer() {
        long orderId = ORDER_IDS.incrementAndGet();

        publish("order.confirmed", confirmed(orderId, "Dara Sok", UUID.randomUUID().toString()));

        Email email = awaitEmail("dara.sok@customers.example", "Order #" + orderId + " confirmed");
        assertThat(email.text())
                .contains("Hi Dara Sok,")
                .contains("2 x Keyboard, total 51.00")
                .contains("Payment reference: ch_order-" + orderId);
    }

    @Test
    void rejectedOrder_explainsTheReasonInCustomerLanguage() {
        long orderId = ORDER_IDS.incrementAndGet();

        publish("order.rejected", """
                {"eventId":"%s","orderId":%d,"customerName":"Vanna","product":"Mouse","quantity":3,
                 "reason":"PAYMENT_DECLINED: INSUFFICIENT_FUNDS","occurredAt":"2026-12-14T08:00:00Z"}
                """.formatted(UUID.randomUUID(), orderId));

        Email email = awaitEmail("vanna@customers.example", "Order #" + orderId + " could not be completed");
        assertThat(email.text()).contains("because the payment was declined").doesNotContain("INSUFFICIENT_FUNDS");
    }

    @Test
    void messageFilter_onlyCancellationsTheCustomerAskedForAreNotified() {
        long compensation = ORDER_IDS.incrementAndGet();
        long customerRequest = ORDER_IDS.incrementAndGet();

        publish("order.cancelled", cancelled(compensation, "Sophea", "PAYMENT_DECLINED"));      // filtered out
        publish("order.cancelled", cancelled(customerRequest, "Sophea", "CUSTOMER_REQUEST"));

        // One consumer, in order: once the second email is there, the first event has been handled too.
        awaitEmail("sophea@customers.example", "Order #" + customerRequest + " cancelled");
        assertThat(emailsWithSubject("sophea@customers.example", "Order #" + compensation + " ")).isEmpty();
    }

    @Test
    void idempotentReceiver_aDuplicateEventIsNotifiedOnce() {
        long orderId = ORDER_IDS.incrementAndGet();
        long marker = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", confirmed(orderId, "Bopha", eventId));
        publish("order.confirmed", confirmed(orderId, "Bopha", eventId)); // the outbox delivered it twice
        publish("order.confirmed", confirmed(marker, "Bopha", UUID.randomUUID().toString()));

        awaitEmail("bopha@customers.example", "Order #" + marker + " confirmed");
        assertThat(emailsWithSubject("bopha@customers.example", "Order #" + orderId + " confirmed")).hasSize(1);
    }

    @Test
    void contentBasedRouter_smsCustomersGetAnSmsInsteadOfAnEmail() {
        long orderId = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", confirmed(orderId, "sms-Dara", eventId));

        await().atMost(Duration.ofSeconds(10)).until(() -> !smsGateway.attempts("order-" + orderId).isEmpty());
        LoggedRequest sms = smsGateway.attempts("order-" + orderId).getFirst();
        assertThat(sms.getHeader("Idempotency-Key")).isEqualTo(eventId);
        assertThat(sms.getHeader("Content-Type")).startsWith("application/json");
        assertThat(sms.getBodyAsString())
                .contains("\"to\":\"" + customerDirectory.lookup("sms-Dara").address() + "\"")
                .contains("Hi sms-Dara: Order #" + orderId + " confirmed");
    }

    @Test
    void retryAdvice_aFlakySmsGatewayIsRetriedOnTheEndpointWithTheSameKey() {
        long orderId = ORDER_IDS.incrementAndGet();

        publish("order.confirmed", confirmed(orderId, FakeSmsGateway.FLAKY, UUID.randomUUID().toString()));

        await().atMost(Duration.ofSeconds(10)).until(() -> smsGateway.attempts("order-" + orderId).size() == 2);
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() ->
                smsGateway.attempts("order-" + orderId).size() == 2); // 503, then 202: done, no third call
        assertThat(smsGateway.attempts("order-" + orderId))
                .extracting(r -> r.getHeader("Idempotency-Key")).containsOnly(
                        smsGateway.attempts("order-" + orderId).getFirst().getHeader("Idempotency-Key"));
    }

    @Test
    void errorChannel_smsGatewayDown_threeAttemptsThenTheDlq_andAReplayIsNotTreatedAsADuplicate() {
        long orderId = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", confirmed(orderId, FakeSmsGateway.DOWN, eventId));

        Message dead = awaitDeadLetter(eventId);
        assertThat(smsGateway.attempts("order-" + orderId)).hasSize(3); // bounded: 1 + 2 retries
        assertThat(redis.hasKey(IdempotencyStore.KEY_PREFIX + eventId)).isFalse(); // Step 7: claim released
        assertThat(dead.getMessageProperties().<String>getHeader("x-exception-message")).contains("503");
        assertThat(dead.getMessageProperties().<String>getHeader("x-failed-component")).contains("http:outbound-gateway");
        assertThat(dead.getMessageProperties().<String>getHeader("x-original-routing-key")).isEqualTo("order.confirmed");

        // Replay the dead letter (same message id). The error flow made the Idempotent Receiver forget the id, so it
        // is processed again (3 more calls) instead of being dropped as a "duplicate".
        rabbit.send(RabbitConfig.ORDERS_EXCHANGE, "order.confirmed", dead);

        await().atMost(Duration.ofSeconds(10)).until(() -> smsGateway.attempts("order-" + orderId).size() == 6);
        awaitDeadLetter(eventId);
    }

    @Test
    void errorChannel_aRequestTheGatewayRejects_isNotRetried() {
        long orderId = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", confirmed(orderId, FakeSmsGateway.REJECTED, eventId));

        Message dead = awaitDeadLetter(eventId);
        assertThat(dead.getMessageProperties().<String>getHeader("x-exception-message")).contains("400");
        assertThat(smsGateway.attempts("order-" + orderId)).hasSize(1);
    }

    @Test
    void errorChannel_aMessageThatIsNotJson_goesStraightToTheDlq() {
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", eventId, "this is not JSON");

        Message dead = awaitDeadLetter(eventId);
        assertThat(dead.getMessageProperties().<String>getHeader("x-failed-component")).contains("transformer");
        assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo("this is not JSON"); // untouched
    }

    // ------------------------------------------------------------------ Step 7: the idempotency store in Redis

    @Test
    void redisIdempotency_aSentNotificationIsRememberedAsDone_forDays() {
        long orderId = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();

        publish("order.confirmed", confirmed(orderId, "Chenda", eventId));

        awaitEmail("chenda@customers.example", "Order #" + orderId + " confirmed");
        String key = IdempotencyStore.KEY_PREFIX + eventId;
        await().atMost(Duration.ofSeconds(5)).until(() -> IdempotencyStore.DONE.equals(redis.opsForValue().get(key)));
        assertThat(redis.getExpire(key)).isGreaterThan(Duration.ofDays(6).toSeconds()); // 7 days, then Redis deletes it
    }

    @Test
    void redisIdempotency_anEventAnotherInstanceAlreadyHandled_isDropped() {
        long orderId = ORDER_IDS.incrementAndGet();
        long marker = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();
        // Another instance of this service (or this one, before a restart) handled it: the store is shared.
        redis.opsForValue().set(IdempotencyStore.KEY_PREFIX + eventId, IdempotencyStore.DONE, Duration.ofMinutes(5));

        publish("order.confirmed", confirmed(orderId, "Rithy", eventId));
        publish("order.confirmed", confirmed(marker, "Rithy", UUID.randomUUID().toString()));

        awaitEmail("rithy@customers.example", "Order #" + marker + " confirmed");
        assertThat(emailsWithSubject("rithy@customers.example", "Order #" + orderId + " confirmed")).isEmpty();
    }

    @Test
    void redisIdempotency_aFilteredOutEventIsDoneToo() {
        String eventId = UUID.randomUUID().toString();

        publish("order.cancelled", eventId, cancelled(ORDER_IDS.incrementAndGet(), "Sophea", "PAYMENT_DECLINED")
                .replaceFirst("\"eventId\":\"[^\"]+\"", "\"eventId\":\"" + eventId + "\""));

        await().atMost(Duration.ofSeconds(10)).until(() ->
                IdempotencyStore.DONE.equals(redis.opsForValue().get(IdempotencyStore.KEY_PREFIX + eventId)));
    }

    @Test
    void redisIdempotency_inProgressBlocksACopy_butARedeliveryAfterACrashTakesOver() {
        String messageId = UUID.randomUUID().toString();

        assertThat(idempotencyStore.claim(messageId, false)).isTrue();   // first delivery: process it
        assertThat(idempotencyStore.claim(messageId, false)).isFalse();  // a copy (outbox duplicate) meanwhile: drop it
        // The consumer died before acknowledging; RabbitMQ delivers the same message again, flagged "redelivered".
        assertThat(idempotencyStore.claim(messageId, true)).isTrue();    // take over, or the notification is lost

        idempotencyStore.complete(messageId);
        assertThat(idempotencyStore.claim(messageId, true)).isFalse();   // once DONE, nothing gets through
    }

    /**
     * Step 9: the inbound adapter continues the trace from the message's traceparent header, the whole flow runs in
     * it (one span per "notification.*" endpoint), and the RestClient passes it on to the SMS gateway.
     */
    @Test
    void tracing_theEventsTraceContinuesThroughTheFlowToTheSmsGateway() {
        long orderId = ORDER_IDS.incrementAndGet();

        // The test plays order-service's outbox relay, traced: the message carries the span's traceparent.
        Span orderService = tracer.nextSpan().name("order-service (played by the test)").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(orderService)) {
            publish("order.confirmed", confirmed(orderId, "sms-Trace", UUID.randomUUID().toString()));
        } finally {
            orderService.end();
        }

        await().atMost(Duration.ofSeconds(10)).until(() -> !smsGateway.attempts("order-" + orderId).isEmpty());
        assertThat(smsGateway.attempts("order-" + orderId).getFirst().getHeader("traceparent"))
                .startsWith("00-" + orderService.context().traceId() + "-");
    }

    @Test
    void integrationGraph_showsTheFlowsComponents() {
        // The same data as GET /actuator/integrationgraph
        List<String> names = integrationGraph.getGraph().nodes().stream().map(IntegrationNode::getName).toList();

        assertThat(names).contains("notification.inbound", "notification.dedupe", "notification.translate",
                "notification.customerFacingOnly", "notification.render", "notification.byChannel",
                "notification.sendEmail", "notification.sendSms",
                "notification.duplicates", "notification.notForCustomers", "notification.errors");
    }

    // ------------------------------------------------------------------ helpers

    private static String confirmed(long orderId, String customerName, String eventId) {
        // "warehouse" is a field we don't know: the tolerant reader ignores it.
        return """
                {"eventId":"%s","orderId":%d,"customerName":"%s","product":"Keyboard","quantity":2,"totalPrice":51.0,
                 "paymentId":"ch_order-%d","occurredAt":"2026-12-14T08:00:00Z","warehouse":"PP-01"}
                """.formatted(eventId, orderId, customerName, orderId);
    }

    private static String cancelled(long orderId, String customerName, String reason) {
        return """
                {"eventId":"%s","orderId":%d,"customerName":"%s","reason":"%s","occurredAt":"2026-12-14T08:00:00Z"}
                """.formatted(UUID.randomUUID(), orderId, customerName, reason);
    }

    /** Publishes like order-service's outbox relay: JSON, message id = eventId. */
    private void publish(String routingKey, String json) {
        String eventId = json.substring(json.indexOf("\"eventId\":\"") + 11, json.indexOf("\"eventId\":\"") + 47);
        publish(routingKey, eventId, json);
    }

    private void publish(String routingKey, String messageId, String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setMessageId(messageId);
        rabbit.send(RabbitConfig.ORDERS_EXCHANGE, routingKey, new Message(body.getBytes(StandardCharsets.UTF_8), props));
    }

    private Email awaitEmail(String to, String subject) {
        AtomicReference<Email> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            emailsWithSubject(to, subject).stream().findFirst().ifPresent(found::set);
            return found.get() != null;
        });
        return found.get();
    }

    private List<Email> emailsWithSubject(String to, String subjectPrefix) {
        return mailpit.emailsTo(to).stream().filter(e -> (e.subject() + " ").startsWith(subjectPrefix)).toList();
    }

    /** Takes messages off the DLQ until the one with this message id shows up. */
    private Message awaitDeadLetter(String messageId) {
        AtomicReference<Message> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            Message message = rabbit.receive(RabbitConfig.DEAD_LETTER_QUEUE, 500);
            if (message != null && messageId.equals(message.getMessageProperties().getMessageId())) {
                found.set(message);
            }
            return found.get() != null;
        });
        return found.get();
    }
}
