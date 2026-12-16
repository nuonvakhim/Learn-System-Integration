package com.example.systemintegration.contracts;

import com.example.systemintegration.contracts.AsyncApiContract.Example;
import com.example.systemintegration.contracts.AsyncApiContract.Reader;
import com.example.systemintegration.contracts.SchemaCompatibility.Direction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 10: the AsyncAPI documents are checked like code. Every example must match its own schema (otherwise the
 * consumers' tests, which publish these examples, would test against a wrong picture), and the v2 event must be a
 * compatible evolution of v1.
 */
class AsyncApiContractTest {

    private static final AsyncApiContract ORDERS = AsyncApiContract.orderEvents();
    private static final AsyncApiContract INVENTORY = AsyncApiContract.inventoryEvents();

    static Stream<Example> allExamples() {
        return Stream.concat(ORDERS.examples().stream(), INVENTORY.examples().stream());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allExamples")
    void everyExampleMatchesItsSchema_evenClosed(Example example) {
        AsyncApiContract contract = ORDERS.examples().contains(example) ? ORDERS : INVENTORY;

        assertThat(contract.validate(example.message(), example.payload(), Reader.PRODUCER)).isEmpty();
    }

    @Test
    void everyMessageHasAnExample_andEveryExampleKnowsItsAddress() {
        assertThat(ORDERS.examples()).extracting(Example::message).contains(
                "OrderCreated", "OrderCancelled", "OrderConfirmedV1", "OrderConfirmedV2", "OrderRejected");
        assertThat(INVENTORY.examples()).extracting(Example::message).contains("StockReserved", "StockRejected");
        assertThat(allExamples()).allSatisfy(example -> assertThat(example.address()).isNotBlank());
    }

    @Test
    void theProducerSendsV2_butTheChannelStillCarriesV1() {
        assertThat(ORDERS.currentMessageAt("order.confirmed")).isEqualTo("OrderConfirmedV2");
        assertThat(ORDERS.messagesAt("order.confirmed")).containsExactly("OrderConfirmedV2", "OrderConfirmedV1");
        assertThat(INVENTORY.currentMessageAt("stock.reserved")).isEqualTo("StockReserved");
    }

    @Test
    void aV2MessageIsStillAValidV1Message_forTolerantReaders() {
        Example v2 = ORDERS.examples("OrderConfirmedV2").getFirst();

        assertThat(ORDERS.validate("OrderConfirmedV1", v2.payload(), Reader.CONSUMER)).isEmpty();
        // ...but only because v1 readers ignore unknown fields. A strict v1 reader would reject it:
        assertThat(ORDERS.validate("OrderConfirmedV1", v2.payload(), Reader.PRODUCER))
                .anySatisfy(error -> assertThat(error).contains("total"));
    }

    @Test
    void v2IsACompatibleEvolutionOfV1() {
        assertThat(SchemaCompatibility.breakingChanges("order.confirmed",
                ORDERS.payloadSchema("OrderConfirmedV1"), ORDERS.payloadSchema("OrderConfirmedV2"), Direction.SENT))
                .isEmpty();
    }

    @Test
    void theContractPhase_droppingTotalPrice_wouldBreakV1Consumers() {
        ObjectNode v3 = (ObjectNode) ORDERS.payloadSchema("OrderConfirmedV2").deepCopy();
        ((ObjectNode) v3.get("properties")).remove("totalPrice");

        assertThat(SchemaCompatibility.breakingChanges("order.confirmed",
                ORDERS.payloadSchema("OrderConfirmedV1"), v3, Direction.SENT))
                .containsExactly("order.confirmed.totalPrice was removed");
    }

    @Test
    void aPayloadMissingARequiredFieldIsRejected() {
        String noPaymentId = """
                {"eventId":"0b7c6a3e-6f53-4c1e-9d55-0d7f4c1b2a04","orderId":1,"customerName":"Dara",
                 "product":"Keyboard","quantity":2,"totalPrice":51.0,"occurredAt":"2026-12-16T09:01:00Z"}
                """;

        assertThat(ORDERS.validate("OrderConfirmedV1", noPaymentId, Reader.CONSUMER))
                .singleElement().asString().contains("paymentId");
    }
}
