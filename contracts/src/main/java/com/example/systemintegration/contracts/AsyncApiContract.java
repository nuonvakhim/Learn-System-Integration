package com.example.systemintegration.contracts;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Step 10: reads an AsyncAPI 3.0 document (JSON) and checks event payloads against it.
 *
 * <p>The document is <b>design-first</b>: written by hand, reviewed like code, and the producer's tests prove the
 * code sends what it says. Its message examples are reused by the consumers' tests, so both sides test against the
 * same file instead of each side's own idea of the event.
 *
 * <p>Two ways to read a schema ({@link Reader}):
 * <ul>
 *   <li>{@link Reader#PRODUCER}: closed. Every field the producer sends must be documented, so the document can't
 *       silently fall behind the code.</li>
 *   <li>{@link Reader#CONSUMER}: open, like a tolerant reader. Unknown fields are allowed: that is what lets the
 *       producer add fields without breaking anybody.</li>
 * </ul>
 */
public final class AsyncApiContract {

    public enum Reader { PRODUCER, CONSUMER }

    /** One message example from the document, with the channel address (routing key) it is sent to. */
    public record Example(String message, String address, String name, JsonNode payload) {
        @Override
        public String toString() {
            return message + " / " + name;
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private final String resource;
    private final JsonNode document;

    private AsyncApiContract(String resource, JsonNode document) {
        this.resource = resource;
        this.document = document;
    }

    /** Loads a document from the classpath, e.g. {@code "contracts/asyncapi/order-events.asyncapi.json"}. */
    public static AsyncApiContract load(String resource) {
        try (InputStream in = AsyncApiContract.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("No contract on the classpath: " + resource);
            }
            return new AsyncApiContract(resource, JSON.readTree(in));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static AsyncApiContract orderEvents() {
        return load("contracts/asyncapi/order-events.asyncapi.json");
    }

    public static AsyncApiContract inventoryEvents() {
        return load("contracts/asyncapi/inventory-events.asyncapi.json");
    }

    public JsonNode document() {
        return document;
    }

    /** The message names (keys of {@code components/messages}) a channel with this address can carry. */
    public List<String> messagesAt(String address) {
        List<String> names = new ArrayList<>();
        for (JsonNode channel : document.path("channels")) {
            if (address.equals(channel.path("address").asString())) {
                channel.path("messages").forEach(m -> names.add(messageName(m)));
            }
        }
        if (names.isEmpty()) {
            throw new IllegalArgumentException(resource + " has no channel with address " + address);
        }
        return names;
    }

    /** The message the producer sends <i>now</i> to this address (the one in its "send" operation). */
    public String currentMessageAt(String address) {
        for (JsonNode operation : document.path("operations")) {
            JsonNode channel = resolve(operation.path("channel"));
            if ("send".equals(operation.path("action").asString())
                    && address.equals(channel.path("address").asString())) {
                return messageName(operation.path("messages").path(0));
            }
        }
        throw new IllegalArgumentException(resource + " has no send operation for " + address);
    }

    /** Every example of every message, with the address it goes to. */
    public List<Example> examples() {
        Map<String, String> addresses = new LinkedHashMap<>();
        for (JsonNode channel : document.path("channels")) {
            channel.path("messages").forEach(m -> addresses.put(messageName(m), channel.path("address").asString()));
        }
        List<Example> examples = new ArrayList<>();
        document.path("components").path("messages").forEachEntry((name, message) ->
                message.path("examples").forEach(example -> examples.add(new Example(name, addresses.get(name),
                        example.path("name").asString(), example.path("payload")))));
        return examples;
    }

    public List<Example> examples(String message) {
        return examples().stream().filter(e -> e.message().equals(message)).toList();
    }

    /** The payload schema of a message, with its {@code $ref}s resolved against this document. */
    public JsonNode payloadSchema(String message) {
        return resolve(message(message).path("payload"));
    }

    /** Validation errors of a payload against a message's schema; empty when it conforms. */
    public List<String> validate(String message, JsonNode payload, Reader reader) {
        ObjectNode root = (ObjectNode) message(message).path("payload").deepCopy();
        ObjectNode components = root.putObject("components");
        JsonNode schemas = document.path("components").path("schemas").deepCopy();
        if (reader == Reader.PRODUCER) {
            close(schemas);
        }
        components.set("schemas", schemas);
        Schema schema = SCHEMAS.getSchema(root);
        return schema.validate(payload).stream().map(Error::toString).toList();
    }

    public List<String> validate(String message, String payloadJson, Reader reader) {
        return validate(message, JSON.readTree(payloadJson), reader);
    }

    private JsonNode message(String name) {
        JsonNode message = document.path("components").path("messages").path(name);
        if (message.isMissingNode()) {
            throw new IllegalArgumentException(resource + " has no message " + name);
        }
        return message;
    }

    /** Follows $refs (operation -> channel message -> components/messages) to the message's name. */
    private String messageName(JsonNode node) {
        JsonNode current = node;
        for (int hops = 0; hops < 5; hops++) {
            String ref = current.path("$ref").asString("");
            if (ref.startsWith("#/components/messages/")) {
                return ref.substring(ref.lastIndexOf('/') + 1);
            }
            if (!ref.startsWith("#/")) {
                break;
            }
            current = document.at(ref.substring(1));
        }
        throw new IllegalArgumentException(resource + ": not a reference to a message: " + node);
    }

    /** Follows local $refs ("#/...") to the node they point at. */
    private JsonNode resolve(JsonNode node) {
        JsonNode current = node;
        for (int hops = 0; hops < 5 && current.path("$ref").asString("").startsWith("#/"); hops++) {
            current = document.at(current.get("$ref").asString().substring(1));
        }
        return current;
    }

    /** Producer view: an object schema with listed properties accepts nothing else. */
    private static void close(JsonNode schema) {
        if (schema instanceof ObjectNode object && object.has("properties") && !object.has("additionalProperties")) {
            object.put("additionalProperties", false);
        }
        if (schema.isContainer()) {
            schema.forEach(AsyncApiContract::close);
        }
    }
}
