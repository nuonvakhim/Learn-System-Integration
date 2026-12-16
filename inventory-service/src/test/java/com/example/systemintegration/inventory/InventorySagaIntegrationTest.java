package com.example.systemintegration.inventory;

import com.example.systemintegration.inventory.RabbitTestSupport.EventCapture;
import com.example.systemintegration.inventory.RabbitTestSupport.Received;
import com.example.systemintegration.inventory.messaging.RabbitConfig;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.systemintegration.inventory.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 4: inventory-service's side of the saga, tested ALONE. Order-service is played by the test, which
 * publishes order-service's JSON onto "orders.events" and inspects inventory's answers on "inventory.events".
 * Each test uses its own product, so stock numbers don't interfere.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class InventorySagaIntegrationTest {

    static final AtomicLong ORDER_IDS = new AtomicLong(System.currentTimeMillis());

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    @Autowired
    ProductStockRepository stock;

    @Autowired
    StockReservationRepository reservations;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    Tracer tracer;

    EventCapture inventoryEvents;

    @BeforeEach
    void captureInventoryEvents() {
        inventoryEvents = new EventCapture(admin, rabbit, json, RabbitConfig.INVENTORY_EXCHANGE, "stock.#");
    }

    @Test
    void reservesStockAndPublishesStockReserved() {
        long orderId = ORDER_IDS.incrementAndGet();
        int before = available("Keyboard");

        publishOrderCreated(orderId, "Keyboard", 2);

        Received event = inventoryEvents.await("stock.reserved", orderId);
        // This is what order-service relies on.
        assertThat(event.body()).containsKeys("eventId", "orderId", "product", "quantity", "occurredAt");
        assertThat(available("Keyboard")).isEqualTo(before - 2);
        assertThat(reservations.findById(orderId)).get()
                .extracting(StockReservation::getStatus).isEqualTo(StockReservation.Status.RESERVED);
        assertThat(mvc.get().uri("/api/stock/Keyboard"))
                .hasStatusOk().bodyJson().extractingPath("$.available").isEqualTo(before - 2);
    }

    /**
     * Step 9: listener (continues the trace from the message) -> transaction -> outbox row -> relay -> send.
     * The answer carries the same trace id as the question, although it left from another thread, later.
     */
    @Test
    void theTraceOfOrderCreatedContinuesOnStockReserved_acrossTheOutbox() {
        long orderId = ORDER_IDS.incrementAndGet();

        // The test plays a traced order-service: publishing inside a span puts its traceparent on the message.
        Span orderService = tracer.nextSpan().name("order-service (played by the test)").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(orderService)) {
            publishOrderCreated(orderId, "Keyboard", 1);
        } finally {
            orderService.end();
        }

        Received reserved = inventoryEvents.await("stock.reserved", orderId);
        assertThat(String.valueOf(reserved.properties().getHeaders().get("traceparent")))
                .startsWith("00-" + orderService.context().traceId() + "-");
    }

    @Test
    void rejectsWhenOutOfStock_andLeavesStockUnchanged() {
        long orderId = ORDER_IDS.incrementAndGet();
        int before = available("Desk");

        publishOrderCreated(orderId, "Desk", 999);

        Received event = inventoryEvents.await("stock.rejected", orderId);
        assertThat(event.body().get("reason")).isEqualTo(InventoryService.OUT_OF_STOCK);
        assertThat(available("Desk")).isEqualTo(before);
    }

    @Test
    void rejectsUnknownProducts() {
        long orderId = ORDER_IDS.incrementAndGet();

        publishOrderCreated(orderId, "Spaceship", 1);

        Received event = inventoryEvents.await("stock.rejected", orderId);
        assertThat(event.body().get("reason")).isEqualTo(InventoryService.UNKNOWN_PRODUCT);
    }

    @Test
    void duplicateOrderCreatedReservesOnlyOnce() {
        long orderId = ORDER_IDS.incrementAndGet();
        int before = available("Monitor");
        String sameEvent = orderCreatedJson(orderId, "Monitor", 1);

        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY, sameEvent);
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY, sameEvent);

        inventoryEvents.await("stock.reserved", orderId);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(available("Monitor")).isEqualTo(before - 1));
    }

    @Test
    void orderCancelledReleasesTheStock_compensation() {
        long orderId = ORDER_IDS.incrementAndGet();
        int before = available("Chair");
        publishOrderCreated(orderId, "Chair", 3);
        inventoryEvents.await("stock.reserved", orderId);
        assertThat(available("Chair")).isEqualTo(before - 3);

        String cancelled = """
                {"eventId":"%s","orderId":%d,"occurredAt":"2026-12-14T00:00:00Z"}
                """.formatted(UUID.randomUUID(), orderId);
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CANCELLED_KEY, cancelled);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(available("Chair")).isEqualTo(before);
            assertThat(reservations.findById(orderId)).get()
                    .extracting(StockReservation::getStatus).isEqualTo(StockReservation.Status.RELEASED);
        });

        // A duplicate cancellation must not give the stock back twice.
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CANCELLED_KEY, cancelled);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(available("Chair")).isEqualTo(before));
    }

    private void publishOrderCreated(long orderId, String product, int quantity) {
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY,
                orderCreatedJson(orderId, product, quantity));
    }

    /** Exactly what order-service sends, including fields inventory ignores (customerName, totalPrice). */
    static String orderCreatedJson(long orderId, String product, int quantity) {
        return """
                {"eventId":"%s","orderId":%d,"customerName":"Dara","product":"%s","quantity":%d,
                 "totalPrice":10.00,"occurredAt":"2026-12-14T00:00:00Z"}
                """.formatted(UUID.randomUUID(), orderId, product, quantity);
    }

    private int available(String product) {
        return stock.findById(product).orElseThrow().getAvailable();
    }
}
