package com.example.systemintegration.notification;

import com.example.systemintegration.contracts.AsyncApiContract;
import com.example.systemintegration.contracts.AsyncApiContract.Example;
import com.example.systemintegration.notification.Mailpit.Email;
import com.example.systemintegration.notification.flow.RabbitConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 10: notification-service as a <b>consumer</b> of order-events.asyncapi.json. It publishes the producer's own
 * documented examples instead of JSON written for this test, so if order-service's document changes, this test runs
 * against the new version. Above all: it must handle <b>both</b> versions of order.confirmed.
 */
@SpringBootTest(properties = "management.endpoints.web.exposure.include=health,integrationgraph") // = NotificationFlowIntegrationTest's context
@Import(TestcontainersConfiguration.class)
class NotificationContractTest {

    private static final AsyncApiContract ORDER_EVENTS = AsyncApiContract.orderEvents();
    private static final Set<String> CONSUMED = Set.of("order.confirmed", "order.rejected", "order.cancelled");
    private static final AtomicLong ORDER_IDS = new AtomicLong(50_000);

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    Mailpit mailpit;

    @Test
    void v1AndV2OfOrderConfirmed_giveTheCustomerTheSameEmail() {
        long v1 = publish(ORDER_EVENTS.examples("OrderConfirmedV1").getFirst());
        long v2 = publish(ORDER_EVENTS.examples("OrderConfirmedV2").getFirst());

        for (long orderId : List.of(v1, v2)) {
            assertThat(awaitEmail("dara@customers.example", "Order #" + orderId + " confirmed").text())
                    .contains("2 x Keyboard, total 51.00 USD")       // v1: totalPrice + the implicit USD
                    .contains("Payment reference: pay-7f3a");
        }
    }

    @Test
    void v2IsReadFromTotal_notFromTheDeprecatedTotalPrice() {
        Example v2 = ORDER_EVENTS.examples("OrderConfirmedV2").getFirst();
        ObjectNode payload = (ObjectNode) v2.payload().deepCopy();
        payload.putObject("total").put("amount", 210_000).put("currency", "KHR");

        long orderId = publish(v2.address(), payload);

        assertThat(awaitEmail("dara@customers.example", "Order #" + orderId + " confirmed").text())
                .contains("total 210000.00 KHR");
    }

    @Test
    void everyCustomerFacingExampleIsNotified() {
        for (Example example : ORDER_EVENTS.examples()) {
            if (!CONSUMED.contains(example.address()) || "PAYMENT_DECLINED".equals(example.payload().path("reason").asString())) {
                continue;  // not for us, or a compensation the Message Filter drops (see NotificationFlowIntegrationTest)
            }
            long orderId = publish(example);
            String to = example.payload().get("customerName").asString().toLowerCase() + "@customers.example";

            assertThat(awaitEmail(to, "Order #" + orderId + " ")).as(example.toString()).isNotNull();
        }
    }

    // ------------------------------------------------------------------ helpers

    private long publish(Example example) {
        return publish(example.address(), (ObjectNode) example.payload().deepCopy());
    }

    /** Publishes a copy of a documented example as a new event (own eventId) for a new order (own orderId). */
    private long publish(String routingKey, ObjectNode payload) {
        long orderId = ORDER_IDS.incrementAndGet();
        String eventId = UUID.randomUUID().toString();
        payload.put("orderId", orderId).put("eventId", eventId);

        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setMessageId(eventId);
        rabbit.send(RabbitConfig.ORDERS_EXCHANGE, routingKey,
                new Message(payload.toString().getBytes(StandardCharsets.UTF_8), props));
        return orderId;
    }

    private Email awaitEmail(String to, String subjectPrefix) {
        AtomicReference<Email> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            mailpit.emailsTo(to).stream().filter(e -> (e.subject() + " ").startsWith(subjectPrefix))
                    .findFirst().ifPresent(found::set);
            return found.get() != null;
        });
        return found.get();
    }
}
