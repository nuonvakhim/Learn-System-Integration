package com.example.systemintegration.contracts;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Step 10: compares two versions of a JSON Schema and lists the changes that would break someone already using
 * the old one. The same rules apply to REST bodies (OpenAPI) and event payloads (AsyncAPI), because both are
 * JSON Schema.
 *
 * <p>Who is broken depends on who <b>writes</b> the data:
 * <ul>
 *   <li><b>Data we send</b> (responses, events): consumers read it. Removing a property, changing its type, or no
 *       longer always sending it breaks them. Adding a property does not (tolerant readers ignore it).</li>
 *   <li><b>Data we receive</b> (request bodies): clients write it. A new <i>required</i> property breaks every
 *       existing client, and so does a removed enum value they may still send.</li>
 * </ul>
 *
 * <p>A teaching-sized checker, not a complete one: it does not follow {@code allOf}/{@code oneOf}, and it doesn't
 * flag a new enum value in a response (which can still break a client with an exhaustive {@code switch}; see the
 * guide). In a real pipeline use a dedicated tool such as oasdiff (Apache-2.0) next to these tests.
 */
public final class SchemaCompatibility {

    /** Is the schema data the service receives (a request body) or data it sends (response, event)? */
    public enum Direction { SENT, RECEIVED }

    private SchemaCompatibility() {
    }

    /** Compares every schema of a {@code components/schemas} map; {@code received} names the request schemas. */
    public static List<String> breakingChanges(JsonNode oldSchemas, JsonNode newSchemas, Set<String> received) {
        List<String> problems = new ArrayList<>();
        for (String name : oldSchemas.propertyNames()) {
            JsonNode newSchema = newSchemas.get(name);
            if (newSchema == null) {
                problems.add("schema " + name + " was removed");
                continue;
            }
            Direction direction = received.contains(name) ? Direction.RECEIVED : Direction.SENT;
            problems.addAll(breakingChanges(name, oldSchemas.get(name), newSchema, direction));
        }
        return problems;
    }

    /** Compares one schema; {@code path} prefixes the messages (e.g. "OrderConfirmed"). */
    public static List<String> breakingChanges(String path, JsonNode oldSchema, JsonNode newSchema,
                                               Direction direction) {
        List<String> problems = new ArrayList<>();
        compare(path, oldSchema, newSchema, direction, problems);
        return problems;
    }

    private static void compare(String path, JsonNode oldSchema, JsonNode newSchema, Direction direction,
                                List<String> problems) {
        String oldType = typeOf(oldSchema);
        String newType = typeOf(newSchema);
        if (!oldType.equals(newType)) {
            problems.add(path + " changed type from " + oldType + " to " + newType);
            return;
        }
        compareEnums(path, oldSchema, newSchema, direction, problems);

        JsonNode oldProperties = oldSchema.path("properties");
        JsonNode newProperties = newSchema.path("properties");
        for (String property : oldProperties.propertyNames()) {
            String propertyPath = path + "." + property;
            JsonNode newProperty = newProperties.get(property);
            if (newProperty == null) {
                problems.add(propertyPath + " was removed");
            } else {
                compare(propertyPath, oldProperties.get(property), newProperty, direction, problems);
            }
        }

        Set<String> oldRequired = names(oldSchema.path("required"));
        Set<String> newRequired = names(newSchema.path("required"));
        if (direction == Direction.SENT) {
            for (String property : oldRequired) {
                if (!newRequired.contains(property) && newProperties.has(property)) {
                    problems.add(path + "." + property + " is no longer always present (was required)");
                }
            }
        } else {
            for (String property : newRequired) {
                if (!oldRequired.contains(property)) {
                    problems.add(path + "." + property + " is newly required: existing clients don't send it");
                }
            }
        }

        if (oldSchema.has("items") && newSchema.has("items")) {
            compare(path + "[]", oldSchema.get("items"), newSchema.get("items"), direction, problems);
        }
    }

    private static void compareEnums(String path, JsonNode oldSchema, JsonNode newSchema, Direction direction,
                                     List<String> problems) {
        if (direction != Direction.RECEIVED || !oldSchema.has("enum")) {
            return;
        }
        Set<String> removed = names(oldSchema.get("enum"));
        removed.removeAll(names(newSchema.path("enum")));
        if (newSchema.has("enum") && !removed.isEmpty()) {
            problems.add(path + " no longer accepts " + removed);
        }
    }

    /**
     * A short description of a schema's type, e.g. {@code integer/int64}, {@code array<string>} or
     * {@code ref:Money}. Two schemas with different descriptions are not interchangeable.
     */
    static String typeOf(JsonNode schema) {
        if (schema.has("$ref")) {
            String ref = schema.get("$ref").asString();
            return "ref:" + ref.substring(ref.lastIndexOf('/') + 1);
        }
        JsonNode type = schema.path("type");
        String name = type.isArray() ? String.join("|", names(type)) : type.asString("any");
        if (schema.has("format")) {
            name += "/" + schema.get("format").asString();
        }
        return name;
    }

    private static Set<String> names(JsonNode array) {
        Set<String> names = new TreeSet<>();
        array.forEach(node -> names.add(node.asString()));
        return names;
    }
}
