package com.example.systemintegration.contracts;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Step 10: what counts as breaking for a REST API, on a tiny hand-written API. */
class OpenApiCompatibilityTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String PUBLISHED = """
            {"paths": {
               "/api/orders": {
                 "post": {"requestBody": {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/CreateOrderRequest"}}}}},
                 "get": {}
               },
               "/api/orders/{id}": {"get": {"parameters": [{"name": "id", "in": "path", "required": true, "schema": {"type": "integer", "format": "int64"}}]}}
             },
             "components": {"schemas": {
               "CreateOrderRequest": {"type": "object", "required": ["product"],
                 "properties": {"product": {"type": "string"}, "note": {"type": "string"}}},
               "OrderResponse": {"type": "object", "required": ["id", "status"],
                 "properties": {"id": {"type": "integer", "format": "int64"},
                                "status": {"type": "string", "enum": ["CREATED", "CONFIRMED"]}}}
             }}}
            """;

    @Test
    void theSameApiIsCompatible() {
        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(PUBLISHED))).isEmpty();
    }

    @Test
    void addingThingsIsCompatible() {
        String current = PUBLISHED
                .replace("\"get\": {}", "\"get\": {}, \"delete\": {}")
                .replace("\"note\": {\"type\": \"string\"}", "\"note\": {\"type\": \"string\"}, \"coupon\": {\"type\": \"string\"}")
                .replace("\"enum\": [\"CREATED\", \"CONFIRMED\"]}", "\"enum\": [\"CREATED\", \"CONFIRMED\"]}, \"paymentId\": {\"type\": \"string\"}");

        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(current))).isEmpty();
    }

    @Test
    void removingAnOperationIsBreaking() {
        String current = PUBLISHED.replace("\"get\": {}", "\"put\": {}");

        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(current)))
                .containsExactly("GET /api/orders was removed");
    }

    @Test
    void aNewRequiredRequestFieldIsBreaking_butANewRequiredResponseFieldIsNot() {
        String current = PUBLISHED
                .replace("\"required\": [\"product\"]", "\"required\": [\"product\", \"note\"]")
                .replace("\"required\": [\"id\", \"status\"]", "\"required\": [\"id\", \"status\", \"paymentId\"]");

        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(current)))
                .containsExactly("CreateOrderRequest.note is newly required: existing clients don't send it");
    }

    @Test
    void removingOrRetypingAResponseFieldIsBreaking() {
        String current = PUBLISHED.replace(
                "\"properties\": {\"id\": {\"type\": \"integer\", \"format\": \"int64\"},",
                "\"properties\": {\"id\": {\"type\": \"string\"},")
                .replace("\"required\": [\"id\", \"status\"]", "\"required\": [\"id\"]");

        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(current))).containsExactly(
                "OrderResponse.id changed type from integer/int64 to string",
                "OrderResponse.status is no longer always present (was required)");
    }

    @Test
    void retypingAPathParameterIsBreaking() {
        String current = PUBLISHED.replace(
                "\"schema\": {\"type\": \"integer\", \"format\": \"int64\"}", "\"schema\": {\"type\": \"string\"}");

        assertThat(OpenApiCompatibility.breakingChanges(json(PUBLISHED), json(current)))
                .containsExactly("GET /api/orders/{id} parameter id changed type from integer/int64 to string");
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }
}
