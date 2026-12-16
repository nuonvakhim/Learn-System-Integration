package com.example.systemintegration.contracts;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Step 10: is the API the code serves now still usable by every client written against the published contract?
 *
 * <p>Breaking, for a REST API:
 * <ul>
 *   <li>a path or an operation (path + HTTP method) disappeared;</li>
 *   <li>an operation gained a required parameter;</li>
 *   <li>a request or response schema changed incompatibly (see {@link SchemaCompatibility}).</li>
 * </ul>
 * Everything else (new paths, new optional fields, new response properties) is a compatible change: publish it as a
 * new revision of the same version. A breaking change needs a new version next to the old one (e.g. {@code /api/v2}),
 * and the old one stays until its clients have moved.
 */
public final class OpenApiCompatibility {

    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "patch", "head", "options");

    private OpenApiCompatibility() {
    }

    public static List<String> breakingChanges(JsonNode published, JsonNode current) {
        List<String> problems = new ArrayList<>();
        JsonNode oldPaths = published.path("paths");
        JsonNode newPaths = current.path("paths");
        for (String path : oldPaths.propertyNames()) {
            JsonNode newPath = newPaths.get(path);
            if (newPath == null) {
                problems.add("path " + path + " was removed");
                continue;
            }
            for (String method : oldPaths.get(path).propertyNames()) {
                if (!METHODS.contains(method)) {
                    continue;
                }
                String operation = method.toUpperCase() + " " + path;
                JsonNode newOperation = newPath.get(method);
                if (newOperation == null) {
                    problems.add(operation + " was removed");
                } else {
                    compareParameters(operation, oldPaths.get(path).get(method), newOperation, problems);
                }
            }
        }
        problems.addAll(SchemaCompatibility.breakingChanges(
                published.path("components").path("schemas"),
                current.path("components").path("schemas"),
                requestSchemas(current)));
        return problems;
    }

    private static void compareParameters(String operation, JsonNode oldOperation, JsonNode newOperation,
                                          List<String> problems) {
        Set<String> oldParameters = new HashSet<>();
        oldOperation.path("parameters").forEach(p -> oldParameters.add(p.path("in").asString() + ":" + p.path("name").asString()));
        for (JsonNode parameter : newOperation.path("parameters")) {
            String key = parameter.path("in").asString() + ":" + parameter.path("name").asString();
            if (parameter.path("required").asBoolean(false) && !oldParameters.contains(key)) {
                problems.add(operation + " has a new required parameter " + key);
            }
        }
        for (JsonNode parameter : oldOperation.path("parameters")) {
            JsonNode schema = parameter.path("schema");
            for (JsonNode newParameter : newOperation.path("parameters")) {
                if (newParameter.path("name").equals(parameter.path("name"))
                        && newParameter.path("in").equals(parameter.path("in"))) {
                    problems.addAll(SchemaCompatibility.breakingChanges(
                            operation + " parameter " + parameter.path("name").asString(), schema,
                            newParameter.path("schema"), SchemaCompatibility.Direction.RECEIVED));
                }
            }
        }
    }

    /** Names of the schemas used as request bodies: for those, the client is the writer. */
    static Set<String> requestSchemas(JsonNode api) {
        Set<String> names = new HashSet<>();
        for (JsonNode path : api.path("paths")) {
            for (JsonNode operation : path) {
                for (JsonNode media : operation.path("requestBody").path("content")) {
                    String ref = media.path("schema").path("$ref").asString("");
                    if (!ref.isEmpty()) {
                        names.add(ref.substring(ref.lastIndexOf('/') + 1));
                    }
                }
            }
        }
        return names;
    }
}
