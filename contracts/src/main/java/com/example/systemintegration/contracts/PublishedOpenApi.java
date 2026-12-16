package com.example.systemintegration.contracts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;

/**
 * Step 10: the REST contract is <b>code-first</b>. springdoc generates OpenAPI from the controllers, and a copy is
 * <i>published</i> (committed) under {@code contracts/src/main/resources/contracts/openapi}. A test in each service
 * calls {@link #verify} with what the service serves now:
 * <ol>
 *   <li>A <b>breaking</b> change fails, always. Fix the code, or add a new API version next to the old one.</li>
 *   <li>A <b>compatible</b> change also fails, until someone publishes it: run the tests with
 *       {@code -PupdateContracts}, then review and commit the changed contract file. That diff is what API
 *       consumers and reviewers read, so no change to the API goes unnoticed.</li>
 * </ol>
 */
public final class PublishedOpenApi {

    /** Set by the build ({@code ./gradlew test -PupdateContracts}): write compatible changes to the published file. */
    public static final String UPDATE_PROPERTY = "contracts.update";

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private PublishedOpenApi() {
    }

    /** @param fileName e.g. {@code order-service.openapi.json}; @param currentJson what /v3/api-docs returns now */
    public static void verify(String fileName, String currentJson) {
        JsonNode current = normalize(JSON.readTree(currentJson));
        JsonNode published = load(fileName);
        boolean update = Boolean.getBoolean(UPDATE_PROPERTY);

        if (published != null) {
            List<String> breaking = OpenApiCompatibility.breakingChanges(published, current);
            if (!breaking.isEmpty()) {
                throw new AssertionError("Breaking change(s) to the published API " + fileName + ":\n - "
                        + String.join("\n - ", breaking)
                        + "\nExisting clients would break. Keep the old contract working (or add a new version, e.g."
                        + " /api/v2) instead.");
            }
            if (published.equals(current)) {
                return;
            }
        }
        Path generated = write(Path.of("build", "contracts", fileName), current);
        if (update) {
            Path source = write(sourceFile(fileName), current);
            System.out.println("Published " + source.toAbsolutePath() + ": review the diff and commit it.");
            return;
        }
        throw new AssertionError((published == null ? "No published contract " : "Unpublished API change in ")
                + fileName + ". The change is backward compatible. The current API is in "
                + generated.toAbsolutePath() + ".\nTo publish it, run the tests with -PupdateContracts,"
                + " then review and commit the contract file.");
    }

    /** The published contract from the classpath, or null if none was published yet. */
    public static JsonNode load(String fileName) {
        try (InputStream in = PublishedOpenApi.class.getClassLoader()
                .getResourceAsStream("contracts/openapi/" + fileName)) {
            return in == null ? null : JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Drops what depends on where the test runs ("servers": http://localhost:random-port) and sorts keys. */
    static JsonNode normalize(JsonNode api) {
        ObjectNode copy = (ObjectNode) api.deepCopy();
        copy.remove("servers");
        return sorted(copy);
    }

    private static JsonNode sorted(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode result = JSON.createObjectNode();
            for (String name : new TreeSet<>(object.propertyNames())) {
                result.set(name, sorted(object.get(name)));
            }
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            node.forEach(element -> result.add(sorted(element)));
            return result;
        }
        return node;
    }

    private static Path write(Path file, JsonNode api) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, JSON.writeValueAsString(api).replace("\r\n", "\n") + "\n");
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** contracts/src/main/resources/contracts/openapi/... found from the service's directory (the test's cwd). */
    private static Path sourceFile(String fileName) {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("settings.gradle"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("Can't find the build's root directory (settings.gradle)");
        }
        return dir.resolve("contracts/src/main/resources/contracts/openapi").resolve(fileName);
    }
}
