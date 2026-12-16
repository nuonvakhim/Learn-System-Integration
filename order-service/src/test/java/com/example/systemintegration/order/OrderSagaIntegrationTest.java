package com.example.systemintegration.order;

import com.example.systemintegration.order.RabbitTestSupport.EventCapture;
import com.example.systemintegration.order.RabbitTestSupport.Received;
import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.messaging.RabbitConfig;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.systemintegration.order.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 4: order-service's side of the saga, tested ALONE. Inventory is played by the test, which publishes
 * inventory's JSON onto "inventory.events" and inspects what order-service puts on "orders.events".
 * Step 5: the payment gateway is a WireMock fake; the customer name picks its behaviour.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OrderSagaIntegrationTest {

    @Autowired
    OrderService orderService;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    FakePaymentGateway paymentGateway;

    @Autowired
    CircuitBreaker paymentGatewayCircuitBreaker;

    EventCapture orderEvents;

    @BeforeEach
    void setUp() {
        orderEvents = new EventCapture(admin, rabbit, json, RabbitConfig.ORDERS_EXCHANGE, "order.#");
        paymentGateway.reset();
        paymentGatewayCircuitBreaker.reset(); // the breaker is a singleton: don't let one test's failures leak
    }

    @Test
    void createdOrderPublishesTheOrderCreatedContract() {
        Order order = create("Keyboard", 2);

        Received event = orderEvents.await("order.created", order.getId());

        // This is what inventory-service relies on. Changing or removing these fields breaks it.
        assertThat(event.body()).containsKeys("eventId", "orderId", "product", "quantity", "occurredAt");
        assertThat(event.body().get("product")).isEqualTo("Keyboard");
        assertThat(event.body().get("quantity")).isEqualTo(2);
        assertThat(event.properties().getMessageId()).isEqualTo(event.body().get("eventId"));
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED); // pending until inventory answers
    }

    @Test
    void stockReservedChargesTheCustomerAndConfirms_duplicatesAndUnknownFieldsAreHarmless() {
        Order order = create("Keyboard", 1);
        String reserved = """
                {"eventId":"%s","orderId":%d,"product":"Keyboard","quantity":1,"warehouse":"PP-01"}
                """.formatted(UUID.randomUUID(), order.getId()); // "warehouse": a field we don't know (tolerant reader)

        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, reserved);
        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, reserved); // duplicate

        awaitStatus(order, OrderStatus.CONFIRMED);
        assertThat(orderService.get(order.getId()).getPaymentId()).isEqualTo("ch_order-" + order.getId());
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(paymentGateway.chargeAttempts("order-" + order.getId())).hasSize(1)); // duplicate: no 2nd charge

        // Step 6 contract: what notification-service needs to tell the customer, without calling us back.
        Received confirmed = orderEvents.await("order.confirmed", order.getId());
        assertThat(confirmed.body()).containsKeys("eventId", "orderId", "customerName", "product", "quantity", "totalPrice",
                "paymentId", "occurredAt");
        assertThat(confirmed.body().get("customerName")).isEqualTo("Dara");
        assertThat(confirmed.body().get("paymentId")).isEqualTo("ch_order-" + order.getId());
    }

    @Test
    void declinedPaymentRejectsTheOrderAndCompensatesTheReservation() {
        Order order = create(FakePaymentGateway.DECLINED, "Keyboard", 1);

        stockReserved(order);

        awaitStatus(order, OrderStatus.REJECTED);
        assertThat(orderService.get(order.getId()).getRejectionReason()).isEqualTo("PAYMENT_DECLINED: INSUFFICIENT_FUNDS");
        // Compensation: tell inventory to give the reserved stock back.
        Received cancelled = orderEvents.await("order.cancelled", order.getId());
        assertThat(cancelled.body().get("reason")).isEqualTo("PAYMENT_DECLINED");
        // Step 6: and the outcome, for the customer. The decline publishes BOTH events.
        Received rejected = orderEvents.await("order.rejected", order.getId());
        assertThat(rejected.body().get("reason")).isEqualTo("PAYMENT_DECLINED: INSUFFICIENT_FUNDS");
        assertThat(rejected.body().get("customerName")).isEqualTo(FakePaymentGateway.DECLINED);
    }

    @Test
    void gatewayDown_orderStaysPendingAndTheMessageEndsInTheDlq_withBoundedCalls() {
        Order order = create(FakePaymentGateway.DOWN, "Keyboard", 1);

        stockReserved(order);

        // Listener attempt 1: 3 HTTP calls (Resilience4j retry). Attempt 2: 2 more calls, then 5 recorded failures
        // open the circuit. Attempts 2 (rest), 3 and 4 fail fast. The Step 2 retry then dead-letters the message.
        Message dead = awaitDeadLetter(order.getId());
        assertThat(dead.getMessageProperties().<String>getHeader("x-exception-message")).contains("circuit breaker is OPEN");

        List<LoggedRequest> attempts = paymentGateway.chargeAttempts("order-" + order.getId());
        assertThat(attempts).hasSize(5); // not 4 listener attempts × 3 HTTP attempts = 12: the breaker cut it short
        assertThat(attempts).extracting(r -> r.getHeader("Idempotency-Key")).containsOnly("order-" + order.getId());
        assertThat(paymentGatewayCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        // Outcome unknown, so neither confirmed nor rejected. A later replay (same key) will finish it.
        assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
    }

    @Test
    void gatewayRejectsOurRequest_noRetry_straightToTheDlq() {
        Order order = create(FakePaymentGateway.BAD_REQUEST, "Keyboard", 1);

        stockReserved(order);

        Message dead = awaitDeadLetter(order.getId());
        assertThat(dead.getMessageProperties().<String>getHeader("x-exception-message")).contains("HTTP 400");
        assertThat(paymentGateway.chargeAttempts("order-" + order.getId())).hasSize(1);
        assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
    }

    @Test
    void stockRejectedRejectsTheOrderWithTheReason() {
        Order order = create("Desk", 999);

        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_REJECTED_KEY, """
                {"eventId":"%s","orderId":%d,"reason":"OUT_OF_STOCK"}
                """.formatted(UUID.randomUUID(), order.getId()));

        awaitStatus(order, OrderStatus.REJECTED);
        assertThat(orderService.get(order.getId()).getRejectionReason()).isEqualTo("OUT_OF_STOCK");
        Received rejected = orderEvents.await("order.rejected", order.getId()); // Step 6
        assertThat(rejected.body()).containsKeys("eventId", "orderId", "customerName", "product", "quantity", "occurredAt");
        assertThat(rejected.body().get("reason")).isEqualTo("OUT_OF_STOCK");
    }

    @Test
    void lateStockReservedAfterRejectionIsIgnored() {
        Order order = create("Desk", 1);
        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_REJECTED_KEY, """
                {"eventId":"%s","orderId":%d,"reason":"OUT_OF_STOCK"}
                """.formatted(UUID.randomUUID(), order.getId()));
        awaitStatus(order, OrderStatus.REJECTED);

        stockReserved(order);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.REJECTED));
        assertThat(paymentGateway.chargeAttempts("order-" + order.getId())).isEmpty();
    }

    @Test
    void cancellingAConfirmedOrderPublishesOrderCancelled() {
        Order order = create("Monitor", 1);
        stockReserved(order);
        awaitStatus(order, OrderStatus.CONFIRMED);

        assertThat(mvc.post().uri("/api/orders/{id}/cancel", order.getId()))
                .hasStatusOk()
                .bodyJson().extractingPath("$.status").isEqualTo("CANCELLED");

        Received event = orderEvents.await("order.cancelled", order.getId());
        assertThat(event.body()).containsKeys("eventId", "orderId", "occurredAt");
        assertThat(event.body().get("reason")).isEqualTo("CUSTOMER_REQUEST");
        assertThat(event.body().get("customerName")).isEqualTo("Dara"); // Step 6, for notification-service
    }

    @Test
    void cancellingAPendingOrderIsRefused() {
        Order order = create("Monitor", 1); // still CREATED: inventory hasn't answered

        assertThat(mvc.post().uri("/api/orders/{id}/cancel", order.getId()))
                .hasStatus(HttpStatus.CONFLICT);
        assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.CREATED);
    }

    private Order create(String product, int quantity) {
        return create("Dara", product, quantity);
    }

    private Order create(String customerName, String product, int quantity) {
        return orderService.create(new CreateOrderRequest(customerName, product, quantity, new BigDecimal("10.00")));
    }

    private void stockReserved(Order order) {
        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, """
                {"eventId":"%s","orderId":%d}
                """.formatted(UUID.randomUUID(), order.getId()));
    }

    private void awaitStatus(Order order, OrderStatus expected) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(expected));
    }

    /** Takes messages off order-service's DLQ until the one for this order shows up. */
    private Message awaitDeadLetter(Long orderId) {
        AtomicReference<Message> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            Message message = rabbit.receive(RabbitConfig.DEAD_LETTER_QUEUE, 500);
            if (message != null && orderId.equals(orderIdOf(message))) {
                found.set(message);
            }
            return found.get() != null;
        });
        return found.get();
    }

    private Long orderIdOf(Message message) {
        Map<?, ?> body = json.readValue(message.getBody(), Map.class);
        return body.get("orderId") instanceof Number n ? n.longValue() : null;
    }
}
