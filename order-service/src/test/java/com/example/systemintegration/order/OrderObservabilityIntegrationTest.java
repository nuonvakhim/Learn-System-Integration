package com.example.systemintegration.order;

import com.example.systemintegration.order.RabbitTestSupport.EventCapture;
import com.example.systemintegration.order.RabbitTestSupport.Received;
import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.messaging.RabbitConfig;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static com.example.systemintegration.order.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 9: what order-service tells the outside world about itself. Traces (does the trace id survive every hop?),
 * logs (do they carry it?), metrics (business + outbox) and health probes.
 * <p>
 * No tracing backend is needed: the trace id is checked where it travels, in the W3C {@code traceparent} header
 * ({@code 00-<trace id: 32 hex>-<parent span id: 16 hex>-<flags>}) of HTTP requests and RabbitMQ messages.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class OrderObservabilityIntegrationTest {

    static final String TRACEPARENT = "traceparent";

    @Autowired
    MockMvcTester mvc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    @Autowired
    Tracer tracer;

    @Autowired
    MeterRegistry meterRegistry;

    @Autowired
    OrderService orderService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    FakePaymentGateway paymentGateway;

    @Autowired
    CircuitBreaker paymentGatewayCircuitBreaker;

    EventCapture orderEvents;

    @BeforeEach
    void setUp() {
        orderEvents = new EventCapture(admin, rabbit, json, RabbitConfig.ORDERS_EXCHANGE, "order.#");
        paymentGateway.reset();
        paymentGatewayCircuitBreaker.reset();
    }

    @Test
    void theCallersTraceFollowsTheOrderThroughTheOutboxOntoTheMessage_andTheLogs(CapturedOutput output) throws Exception {
        String traceId = newTraceId();
        String callerSpanId = "00f067aa0ba902b7";

        MockHttpServletResponse response = mvc.post().uri("/api/orders")
                .header(TRACEPARENT, "00-" + traceId + "-" + callerSpanId + "-01") // as a traced client would send
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"customerName":"Dara","product":"Keyboard","quantity":1,"unitPrice":25.00}""")
                .exchange().getResponse();

        assertThat(response.getStatus()).isEqualTo(HttpStatus.CREATED.value());
        assertThat(response.getHeader("X-Trace-Id")).isEqualTo(traceId); // the caller can quote it to support
        long orderId = json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();

        // HTTP request -> transaction -> outbox row -> relay (another thread, later) -> RabbitMQ: still the same trace.
        Received created = orderEvents.await("order.created", orderId);
        String traceparent = traceparentOf(created);
        assertThat(traceparent).startsWith("00-" + traceId + "-");
        assertThat(traceparent).doesNotContain(callerSpanId); // a new span (the send), child of ours

        // Every log line written while handling the request carries the trace id: grep the logs of ALL services for it.
        assertThat(output.getOut().lines().filter(line -> line.contains("Order " + orderId + " saved")))
                .singleElement().asString().contains(traceId);
    }

    @Test
    void aStockReservedEventKeepsItsTrace_throughThePaymentCall_toTheOrderConfirmedEvent() {
        Order order = orderService.create(new CreateOrderRequest("Dara", "Keyboard", 1, new BigDecimal("10.00")));

        // The test plays a traced inventory-service: it publishes inside a span, so the message carries a traceparent.
        Span inventory = tracer.nextSpan().name("inventory-service (played by the test)").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(inventory)) {
            publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, """
                    {"eventId":"%s","orderId":%d}""".formatted(UUID.randomUUID(), order.getId()));
        } finally {
            inventory.end();
        }
        String traceId = inventory.context().traceId();

        // @RabbitListener -> OrderPaymentStep -> Feign -> payment gateway: the HTTP call carries the trace on.
        await().atMost(Duration.ofSeconds(10)).until(() -> !paymentGateway.chargeAttempts("order-" + order.getId()).isEmpty());
        LoggedRequest charge = paymentGateway.chargeAttempts("order-" + order.getId()).getFirst();
        assertThat(charge.getHeader(TRACEPARENT)).startsWith("00-" + traceId + "-");

        // ...and so does the event that tells notification-service the outcome.
        assertThat(traceparentOf(orderEvents.await("order.confirmed", order.getId()))).startsWith("00-" + traceId + "-");
    }

    @Test
    void businessCountersCountOnlyCommittedOrders() {
        double before = createdCount("api");
        CreateOrderRequest request = new CreateOrderRequest("Dara", "Keyboard", 1, new BigDecimal("10.00"));

        transactionTemplate.executeWithoutResult(status -> {
            orderService.create(request);
            status.setRollbackOnly(); // the order never existed...
        });
        assertThat(createdCount("api")).isEqualTo(before); // ...so it was not counted

        orderService.create(request);
        assertThat(createdCount("api")).isEqualTo(before + 1);
    }

    /**
     * Spring Boot TESTS switch metric export off (only an in-memory registry, no /actuator/prometheus) unless the class
     * has {@code @AutoConfigureMetrics}, which would cost this class its own application context. So here the meters
     * are checked through /actuator/metrics; the Prometheus format is checked end to end (PlaceOrderSagaEndToEndTest),
     * where the services run as real applications.
     */
    @Test
    void businessOutboxAndHttpMetrics_withTheApplicationTag() {
        orderService.create(new CreateOrderRequest("Dara", "Keyboard", 1, new BigDecimal("10.00")));
        await().atMost(Duration.ofSeconds(10)).until(() -> meterRegistry.find("outbox.events.delay").timer() != null
                && meterRegistry.find("outbox.events.delay").timer().count() > 0);
        assertThat(mvc.get().uri("/actuator/health")).hasStatusOk(); // at least one HTTP request in this context

        assertThat(mvc.get().uri("/actuator/metrics")).hasStatusOk().bodyJson().extractingPath("$.names").asArray()
                .contains("orders.received",           // business
                        "outbox.events.pending",       // gauge: waiting now
                        "outbox.events.published",     // counter: throughput
                        "outbox.events.delay",         // timer: the outbox's lag
                        "http.server.requests");       // free, from Spring MVC's observation
        assertThat(mvc.get().uri("/actuator/metrics/orders.received")).hasStatusOk()
                .bodyJson().extractingPath("$.availableTags[*].tag").asArray().contains("application", "channel");
    }

    @Test
    void livenessAndReadinessProbes() {
        // Liveness: "is this process broken beyond repair?" (restart it). Readiness: "may it take traffic now?"
        // Neither includes the database or RabbitMQ: a broker outage must not make Kubernetes restart every instance.
        assertThat(mvc.get().uri("/actuator/health/liveness")).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("UP");
        assertThat(mvc.get().uri("/actuator/health/readiness")).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("UP");
        // The full report still shows every dependency, for people and dashboards.
        assertThat(mvc.get().uri("/actuator/health")).bodyJson().extractingPath("$.components")
                .asMap().containsKeys("db", "rabbit", "redis", "livenessState", "readinessState");
    }

    private double createdCount(String channel) {
        Counter counter = meterRegistry.find("orders.received").tag("channel", channel).counter();
        return counter == null ? 0 : counter.count();
    }

    private static String traceparentOf(Received event) {
        Object header = event.properties().getHeaders().get(TRACEPARENT);
        assertThat(header).as("traceparent header on " + event.properties().getReceivedRoutingKey()).isNotNull();
        return header.toString();
    }

    private static String newTraceId() {
        byte[] bytes = new byte[16];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
