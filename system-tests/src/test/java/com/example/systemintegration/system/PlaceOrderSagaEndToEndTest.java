package com.example.systemintegration.system;

import com.example.systemintegration.notification.Mailpit;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import com.example.systemintegration.contracts.PublishedOpenApi;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 4 end-to-end: real order-service + real inventory-service + real RabbitMQ, driven only through
 * their HTTP APIs, as a client would. No mocks, no shortcuts into either database.
 * Step 5: plus the external payment gateway (WireMock fake), reached over real HTTP.
 * Step 6: plus notification-service. We check what the customer receives: an email in Mailpit, or an SMS.
 * Step 9: plus tracing (one trace id across everything, collected by Jaeger) and Prometheus metrics.
 * Step 10: the running services serve the published OpenAPI contracts.
 */
class PlaceOrderSagaEndToEndTest {

    static LocalSystem system;
    static RestClient orders;
    static RestClient inventory;

    @BeforeAll
    static void startSystem() {
        system = LocalSystem.start(); // random free ports
        orders = RestClient.create(system.orderServiceUrl());
        inventory = RestClient.create(system.inventoryServiceUrl());
    }

    @AfterAll
    static void stopSystem() {
        if (system != null) {
            system.close();
        }
    }

    @Test
    void happyPath_orderIsConfirmedAndStockIsReserved() {
        int before = stock("Keyboard");

        long id = placeOrder("Keyboard", 2);

        awaitStatus(id, "CONFIRMED");
        assertThat(order(id).get("paymentId")).isEqualTo("ch_order-" + id); // charged via the payment gateway
        assertThat(stock("Keyboard")).isEqualTo(before - 2);
        assertThat(awaitEmail("dara@customers.example", "Order #" + id + " confirmed").text())
                .contains("2 x Keyboard") // Step 6: the customer is told
                .containsPattern("total \\d+\\.\\d{2} USD"); // Step 10: order.confirmed v2 (total + currency) end to end
    }

    @Test
    void notEnoughStock_orderIsRejectedWithTheReason() {
        int before = stock("Desk");

        long id = placeOrder("Desk", 999);

        awaitStatus(id, "REJECTED");
        assertThat(order(id).get("rejectionReason")).isEqualTo("OUT_OF_STOCK");
        assertThat(awaitEmail("dara@customers.example", "Order #" + id + " could not be completed").text())
                .contains("the product is out of stock");
        assertThat(stock("Desk")).isEqualTo(before);
    }

    @Test
    void cancellation_compensatesByReleasingTheStock() {
        int before = stock("Chair");
        long id = placeOrder("Chair", 4);
        awaitStatus(id, "CONFIRMED");
        assertThat(stock("Chair")).isEqualTo(before - 4);

        Map<?, ?> cancelled = orders.post().uri("/api/orders/{id}/cancel", id).retrieve().body(Map.class);

        assertThat(cancelled.get("status")).isEqualTo("CANCELLED");
        // Eventual consistency: the order says CANCELLED at once; the stock comes back a moment later.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(stock("Chair")).isEqualTo(before));
        awaitEmail("dara@customers.example", "Order #" + id + " cancelled");
    }

    @Test
    void transientFailureInInventory_isRetriedAndTheOrderStillCompletes() {
        long id = placeOrder("flaky", 1); // inventory fails twice, the retry with backoff recovers

        awaitStatus(id, "CONFIRMED");
    }

    @Test
    void declinedPayment_rejectsTheOrderAndGivesTheReservedStockBack() {
        int before = stock("Mouse");

        long id = placeOrder(FakePaymentGateway.DECLINED, "Mouse", 3);

        // Inventory reserved 3 Mice, then the payment was declined: order-service compensates with
        // order.cancelled, and inventory releases them. Two services, one undo, no distributed transaction.
        awaitStatus(id, "REJECTED");
        assertThat(order(id).get("rejectionReason")).isEqualTo("PAYMENT_DECLINED: INSUFFICIENT_FUNDS");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(stock("Mouse")).isEqualTo(before));

        // Step 6: ONE email about it. order.cancelled (an internal compensation) is filtered out by notification-service;
        // order.rejected is the one the customer hears about. Both left the outbox together, so a second email would
        // show up within the next second if the filter didn't work.
        awaitEmail("declined@customers.example", "Order #" + id + " could not be completed");
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(system.mailpit().emailsTo("declined@customers.example"))
                        .noneMatch(email -> email.subject().equals("Order #" + id + " cancelled")));
    }

    @Test
    void flakyPaymentGateway_isRetriedAndTheOrderStillCompletes() {
        system.paymentGateway().reset(); // the fake fails the first call after a reset

        long id = placeOrder(FakePaymentGateway.FLAKY, "Keyboard", 1);

        awaitStatus(id, "CONFIRMED");
        assertThat(order(id).get("paymentId")).isEqualTo("ch_order-" + id);
    }

    @Test
    void smsCustomer_getsAnSmsInsteadOfAnEmail() {
        long id = placeOrder("sms-Vanna", "Keyboard", 1);

        awaitStatus(id, "CONFIRMED");
        await().atMost(Duration.ofSeconds(15)).until(() -> !system.smsGateway().attempts("order-" + id).isEmpty());
        assertThat(system.smsGateway().attempts("order-" + id).getFirst().getBodyAsString())
                .contains("Hi sms-Vanna: Order #" + id + " confirmed");
        assertThat(system.mailpit().emailsTo("sms-vanna@customers.example")).isEmpty();
    }

    /**
     * Step 9: the client starts a trace; the SAME trace id reaches every hop, through two outboxes, three services,
     * RabbitMQ (three times) and both external gateways. Then Jaeger, which received the spans of every service
     * over OTLP, holds them as ONE trace.
     */
    @Test
    void oneTraceIdFollowsTheOrderThroughEveryServiceAndBothGateways() {
        String traceId = newTraceId();

        ResponseEntity<Map> created = orders.post().uri("/api/orders")
                .header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01") // as a traced client (or gateway) would
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("customerName", "sms-Trace", "product", "Keyboard", "quantity", 1, "unitPrice", 10.00))
                .retrieve()
                .toEntity(Map.class);
        assertThat(created.getHeaders().getFirst("X-Trace-Id")).isEqualTo(traceId);
        long id = ((Number) created.getBody().get("id")).longValue();
        awaitStatus(id, "CONFIRMED");

        // order -> outbox -> RabbitMQ -> inventory -> outbox -> RabbitMQ -> order -> Feign -> payment gateway
        assertThat(system.paymentGateway().chargeAttempts("order-" + id).getFirst().getHeader("traceparent"))
                .startsWith("00-" + traceId + "-");
        // order -> outbox -> RabbitMQ -> notification (Spring Integration flow) -> RestClient -> SMS gateway
        await().atMost(Duration.ofSeconds(15)).until(() -> !system.smsGateway().attempts("order-" + id).isEmpty());
        assertThat(system.smsGateway().attempts("order-" + id).getFirst().getHeader("traceparent"))
                .startsWith("00-" + traceId + "-");

        // Jaeger: one trace, with spans from all three services (spans are exported in batches: wait a little).
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() ->
                assertThat(servicesInJaegerTrace(traceId))
                        .contains("order-service", "inventory-service", "notification-service"));
    }

    @Test
    void everyServiceExposesPrometheusMetrics_taggedWithItsName() {
        long id = placeOrder("Keyboard", 1);
        awaitStatus(id, "CONFIRMED"); // both outboxes have published something by now

        assertThat(prometheus(system.orderServiceUrl()))
                .contains("orders_received_total{application=\"order-service\",channel=\"api\"}")
                .contains("orders_status_changes_total{application=\"order-service\",status=\"confirmed\"}")
                .contains("outbox_events_delay_seconds_bucket{application=\"order-service\"")
                .contains("outbox_events_pending{application=\"order-service\"}")
                .contains("outbox_events_published_total{application=\"order-service\"}");
        assertThat(prometheus(system.inventoryServiceUrl()))
                .contains("outbox_events_delay_seconds_bucket{application=\"inventory-service\"");
        assertThat(prometheus(system.notificationServiceUrl()))
                .contains("{application=\"notification-service\"");
    }

    /** Step 10: the real servers (not MockMvc) serve exactly the published contracts, and Swagger UI. */
    @Test
    void theRunningServicesServeThePublishedContracts() {
        PublishedOpenApi.verify("order-service.openapi.json",
                orders.get().uri("/v3/api-docs/orders").retrieve().body(String.class));
        PublishedOpenApi.verify("inventory-service.openapi.json",
                inventory.get().uri("/v3/api-docs/stock").retrieve().body(String.class));
        assertThat(orders.get().uri("/swagger-ui/index.html").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(200);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> servicesInJaegerTrace(String traceId) {
        Map<String, Object> response = RestClient.create(system.jaegerUrl()).get().uri("/api/traces/{id}", traceId)
                .retrieve()
                .onStatus(status -> status.value() == 404, (request, notYet) -> { }) // not exported yet
                .body(Map.class);
        List<Map<String, Object>> traces = response == null ? List.of() : (List<Map<String, Object>>) response.get("data");
        if (traces == null || traces.isEmpty()) {
            return Set.of();
        }
        Map<String, Map<String, Object>> processes = (Map<String, Map<String, Object>>) traces.getFirst().get("processes");
        return processes.values().stream().map(p -> (String) p.get("serviceName")).collect(Collectors.toSet());
    }

    private static String prometheus(String serviceUrl) {
        return RestClient.create(serviceUrl).get().uri("/actuator/prometheus").retrieve().body(String.class);
    }

    private static String newTraceId() {
        byte[] bytes = new byte[16];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private long placeOrder(String product, int quantity) {
        return placeOrder("Dara", product, quantity);
    }

    private long placeOrder(String customerName, String product, int quantity) {
        Map<?, ?> created = orders.post().uri("/api/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("customerName", customerName, "product", product, "quantity", quantity, "unitPrice", 10.00))
                .retrieve()
                .body(Map.class);
        assertThat(created.get("status")).isEqualTo("CREATED"); // pending: inventory hasn't answered yet
        return ((Number) created.get("id")).longValue();
    }

    private Map<?, ?> order(long id) {
        return orders.get().uri("/api/orders/{id}", id).retrieve().body(Map.class);
    }

    private void awaitStatus(long id, String status) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(order(id).get("status")).isEqualTo(status));
    }

    private Mailpit.Email awaitEmail(String to, String subject) {
        AtomicReference<Mailpit.Email> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(20)).until(() -> {
            system.mailpit().emailsTo(to).stream().filter(e -> e.subject().equals(subject)).findFirst().ifPresent(found::set);
            return found.get() != null;
        });
        return found.get();
    }

    private int stock(String product) {
        Map<?, ?> body = inventory.get().uri("/api/stock/{product}", product).retrieve().body(Map.class);
        return ((Number) body.get("available")).intValue();
    }
}
