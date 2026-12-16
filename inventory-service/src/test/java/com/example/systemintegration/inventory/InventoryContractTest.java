package com.example.systemintegration.inventory;

import com.example.systemintegration.contracts.AsyncApiContract;
import com.example.systemintegration.contracts.AsyncApiContract.Example;
import com.example.systemintegration.contracts.AsyncApiContract.Reader;
import com.example.systemintegration.contracts.PublishedOpenApi;
import com.example.systemintegration.inventory.RabbitTestSupport.EventCapture;
import com.example.systemintegration.inventory.RabbitTestSupport.Received;
import com.example.systemintegration.inventory.messaging.RabbitConfig;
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
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static com.example.systemintegration.inventory.InventorySagaIntegrationTest.ORDER_IDS;
import static com.example.systemintegration.inventory.InventorySagaIntegrationTest.orderCreatedJson;
import static com.example.systemintegration.inventory.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 10: inventory-service against its contracts. Same three checks as order-service's {@code OrderContractTest}:
 * the REST API is the published OpenAPI file; every event it sends is documented in inventory-events.asyncapi.json;
 * and the examples of order-events.asyncapi.json (order-service's document) drive it correctly.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class InventoryContractTest {

    private static final AsyncApiContract INVENTORY_EVENTS = AsyncApiContract.inventoryEvents();
    private static final AsyncApiContract ORDER_EVENTS = AsyncApiContract.orderEvents();

    @Autowired
    MockMvcTester mvc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    @Autowired
    StockReservationRepository reservations;

    EventCapture inventoryEvents;

    @BeforeEach
    void setUp() {
        inventoryEvents = new EventCapture(admin, rabbit, json, RabbitConfig.INVENTORY_EXCHANGE, "stock.#");
    }

    @Test
    void thePublicApiIsThePublishedContract() throws Exception {
        String current = mvc.get().uri("/v3/api-docs/stock").exchange().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        PublishedOpenApi.verify("inventory-service.openapi.json", current);
    }

    @Test
    void everyEventInventorySends_isDocumented() {
        long reserved = ORDER_IDS.incrementAndGet();
        long outOfStock = ORDER_IDS.incrementAndGet();
        long unknown = ORDER_IDS.incrementAndGet();

        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY, orderCreatedJson(reserved, "Keyboard", 1));
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY, orderCreatedJson(outOfStock, "Desk", 999));
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY, orderCreatedJson(unknown, "Spaceship", 1));

        assertConformsToContract(inventoryEvents.await("stock.reserved", reserved));
        assertConformsToContract(inventoryEvents.await("stock.rejected", outOfStock));
        assertConformsToContract(inventoryEvents.await("stock.rejected", unknown));
    }

    @Test
    void orderServicesExamplesReserveAndReleaseStock() {
        long orderId = ORDER_IDS.incrementAndGet();

        publishExample("OrderCreated", orderId);
        inventoryEvents.await("stock.reserved", orderId);
        publishExample("OrderCancelled", orderId);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(reservations.findById(orderId)).get()
                        .extracting(StockReservation::getStatus).isEqualTo(StockReservation.Status.RELEASED));
    }

    private void assertConformsToContract(Received event) {
        String routingKey = event.properties().getReceivedRoutingKey();
        String message = INVENTORY_EVENTS.currentMessageAt(routingKey);

        assertThat(INVENTORY_EVENTS.validate(message, json.valueToTree(event.body()), Reader.PRODUCER))
                .as("%s against inventory-events.asyncapi.json: %s", routingKey, event.body())
                .isEmpty();
    }

    /** Publishes order-service's first documented example of this message, for one of our test orders. */
    private void publishExample(String message, long orderId) {
        Example example = ORDER_EVENTS.examples(message).getFirst();
        ObjectNode payload = (ObjectNode) example.payload().deepCopy();
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("orderId", orderId);
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, example.address(), payload.toString());
    }
}
