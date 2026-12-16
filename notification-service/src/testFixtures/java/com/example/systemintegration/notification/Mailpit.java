package com.example.systemintegration.notification;

import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;

/**
 * Step 6: Mailpit, a fake SMTP server with a web UI (MIT license), in Docker. It accepts every email and
 * delivers none, so tests and local runs can send "real" email safely. Open {@link #webUrl()} in a browser to see
 * the emails; tests read them through its REST API.
 */
public class Mailpit extends GenericContainer<Mailpit> {

    public static final int SMTP_PORT = 1025;
    public static final int HTTP_PORT = 8025;

    private RestClient api;

    public Mailpit() {
        super(DockerImageName.parse("axllent/mailpit:v1.28"));
        withExposedPorts(SMTP_PORT, HTTP_PORT);
        waitingFor(Wait.forHttp("/livez").forPort(HTTP_PORT));
    }

    public int smtpPort() {
        return getMappedPort(SMTP_PORT);
    }

    public String webUrl() {
        return "http://" + getHost() + ":" + getMappedPort(HTTP_PORT);
    }

    /** All emails to this address, newest first. */
    public List<Email> emailsTo(String address) {
        Map<?, ?> page = api().get().uri("/api/v1/messages?limit=500").retrieve().body(Map.class);
        return ((List<?>) page.get("messages")).stream()
                .map(Map.class::cast)
                .filter(summary -> recipients(summary).contains(address))
                .map(summary -> {
                    String id = (String) summary.get("ID");
                    Map<?, ?> full = api().get().uri("/api/v1/message/{id}", id).retrieve().body(Map.class);
                    return new Email(id, (String) summary.get("Subject"), recipients(summary), (String) full.get("Text"));
                })
                .toList();
    }

    public void deleteAll() {
        api().delete().uri("/api/v1/messages").retrieve().toBodilessEntity();
    }

    private static List<String> recipients(Map<?, ?> summary) {
        return ((List<?>) summary.get("To")).stream().map(to -> (String) ((Map<?, ?>) to).get("Address")).toList();
    }

    private RestClient api() {
        if (api == null) {
            api = RestClient.create(webUrl());
        }
        return api;
    }

    public record Email(String id, String subject, List<String> to, String text) {
    }
}
