package com.example.systemintegration.order;

import com.example.systemintegration.contracts.AsyncApiContract;
import com.example.systemintegration.contracts.AsyncApiContract.Example;
import com.example.systemintegration.contracts.AsyncApiContract.Reader;
import com.example.systemintegration.contracts.PublishedOpenApi;
import com.example.systemintegration.order.RabbitTestSupport.EventCapture;
import com.example.systemintegration.order.RabbitTestSupport.Received;
import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.messaging.RabbitConfig;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static com.example.systemintegration.order.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 10: order-service against its contracts (module {@code contracts}).
 * <ul>
 *   <li><b>REST, as provider</b>: what springdoc generates must match the published OpenAPI file.</li>
 *   <li><b>Events, as producer</b>: every event it really sends must match order-events.asyncapi.json, closed (no
 *       undocumented fields).</li>
 *   <li><b>Events, as consumer</b>: the examples in inventory-events.asyncapi.json, inventory's own document, must
 *       drive the saga. If inventory changes its examples, this test tells us before production does.</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OrderContractTest {

    private static final AsyncApiContract ORDER_EVENTS = AsyncApiContract.orderEvents();
    private static final AsyncApiContract INVENTORY_EVENTS = AsyncApiContract.inventoryEvents();

    @Autowired
    MockMvcTester mvc;

    @Autowired
    OrderService orderService;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    EventCapture orderEvents;

    @BeforeEach
    void setUp() {
        orderEvents = new EventCapture(admin, rabbit, json, RabbitConfig.ORDERS_EXCHANGE, "order.#");
    }

    @Test
    void thePublicApiIsThePublishedContract() throws Exception {
        String current = mvc.get().uri("/v3/api-docs/orders").exchange().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        PublishedOpenApi.verify("order-service.openapi.json", current);
    }

    @Test
    void theAdminEndpointsAreDocumentedButNotPartOfThePublicContract() {
        assertThat(mvc.get().uri("/v3/api-docs/orders")).hasStatusOk().bodyJson()
                .extractingPath("$.paths").asMap().containsOnlyKeys("/api/orders", "/api/orders/{id}", "/api/orders/{id}/cancel");
        assertThat(mvc.get().uri("/v3/api-docs/admin")).hasStatusOk().bodyJson()
                .extractingPath("$.paths").asMap().containsKeys("/admin/order-imports/run", "/api/admin/payment-gateway");
        assertThat(mvc.get().uri("/swagger-ui/index.html")).hasStatusOk();
    }

    @Test
    void everyEventOrderServiceSends_isDocumented() {
        Order confirmed = create("Dara");
        publishExample("StockReserved", confirmed.getId());
        awaitStatus(confirmed, OrderStatus.CONFIRMED);
        orderService.cancel(confirmed.getId());                 // order.cancelled, reason CUSTOMER_REQUEST

        Order declined = create(FakePaymentGateway.DECLINED);
        publishExample("StockReserved", declined.getId());      // order.cancelled (PAYMENT_DECLINED) + order.rejected

        assertConformsToContract(orderEvents.await("order.created", confirmed.getId()));
        assertConformsToContract(orderEvents.await("order.confirmed", confirmed.getId()));
        assertConformsToContract(orderEvents.await("order.cancelled", confirmed.getId()));
        assertConformsToContract(orderEvents.await("order.cancelled", declined.getId()));
        assertConformsToContract(orderEvents.await("order.rejected", declined.getId()));
    }

    @Test
    void orderConfirmedIsV2_andStillCarriesTheV1Field() {
        Order order = create("Dara");
        publishExample("StockReserved", order.getId());

        JsonNode event = json.valueToTree(orderEvents.await("order.confirmed", order.getId()).body());

        assertThat(event.get("eventVersion").asInt()).isEqualTo(2);
        assertThat(event.at("/total/currency").asString()).isEqualTo("USD");
        assertThat(event.at("/total/amount").decimalValue()).isEqualByComparingTo(event.get("totalPrice").decimalValue());
        assertThat(ORDER_EVENTS.validate("OrderConfirmedV1", event, Reader.CONSUMER))
                .as("a v1 consumer can still read it").isEmpty();
    }

    @Test
    void inventorysExamplesDriveTheSaga() {
        Order reserved = create("Dara");
        Order rejected = create("Dara");

        publishExample("StockReserved", reserved.getId());
        publishExample("StockRejected", rejected.getId());

        awaitStatus(reserved, OrderStatus.CONFIRMED);
        awaitStatus(rejected, OrderStatus.REJECTED);
        assertThat(orderService.get(rejected.getId()).getRejectionReason()).isEqualTo("OUT_OF_STOCK");
    }

    private void assertConformsToContract(Received event) {
        String routingKey = event.properties().getReceivedRoutingKey();
        String message = ORDER_EVENTS.currentMessageAt(routingKey);

        assertThat(ORDER_EVENTS.validate(message, json.valueToTree(event.body()), Reader.PRODUCER))
                .as("%s (%s) against order-events.asyncapi.json: %s", routingKey, message, event.body())
                .isEmpty();
    }

    /** Publishes inventory's first documented example of this message, for one of our orders. */
    private void publishExample(String message, Long orderId) {
        Example example = INVENTORY_EVENTS.examples(message).getFirst();
        ObjectNode payload = (ObjectNode) example.payload().deepCopy();
        payload.put("eventId", UUID.randomUUID().toString());   // a new event, not a duplicate of the example
        payload.put("orderId", orderId);
        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, example.address(), payload.toString());
    }

    private Order create(String customerName) {
        return orderService.create(new CreateOrderRequest(customerName, "Keyboard", 2, new BigDecimal("25.50")));
    }

    private void awaitStatus(Order order, OrderStatus expected) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(expected));
    }
}
