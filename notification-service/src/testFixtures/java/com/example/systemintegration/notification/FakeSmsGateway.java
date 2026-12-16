package com.example.systemintegration.notification;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;

/**
 * Step 6: a fake external SMS gateway (WireMock), like Step 5's FakePaymentGateway. Customers whose name starts
 * with "sms-" are notified by SMS (see CustomerDirectory). The SMS text starts with "Hi &lt;name&gt;", and the
 * name decides how the fake answers:
 *
 * <table>
 *   <tr><th>customerName</th><th>gateway answers</th><th>notification-service should</th></tr>
 *   <tr><td>sms-(anything else)</td><td>202 QUEUED</td><td>log the message id</td></tr>
 *   <tr><td>{@value #FLAKY}</td><td>503 once, then 202 (per reset)</td><td>retry on the endpoint, succeed</td></tr>
 *   <tr><td>{@value #DOWN}</td><td>503 every time</td><td>3 attempts, then the DLQ</td></tr>
 *   <tr><td>{@value #REJECTED}</td><td>400</td><td>no retry, straight to the DLQ</td></tr>
 * </table>
 * A request without an Idempotency-Key header gets 400.
 */
public final class FakeSmsGateway implements AutoCloseable {

    public static final String FLAKY = "sms-flaky";
    public static final String DOWN = "sms-down";
    public static final String REJECTED = "sms-rejected";

    static final String MESSAGES = "/v1/messages";

    private final WireMockServer server;

    private FakeSmsGateway(int port) {
        this.server = new WireMockServer(options().port(port).globalTemplating(true));
    }

    /** @param port 0 for a random free port */
    public static FakeSmsGateway start(int port) {
        FakeSmsGateway gateway = new FakeSmsGateway(port);
        gateway.server.start();
        gateway.installStubs();
        return gateway;
    }

    public String baseUrl() {
        return server.baseUrl();
    }

    /** Forget recorded requests and restart scenarios ({@value #FLAKY} fails once again). */
    public void reset() {
        server.resetAll();
        installStubs();
    }

    /** Every send attempt for one reference (e.g. "order-42"), oldest first. */
    public List<LoggedRequest> attempts(String reference) {
        RequestPatternBuilder pattern = postRequestedFor(urlEqualTo(MESSAGES))
                .withRequestBody(matchingJsonPath("$.reference", equalTo(reference)));
        return server.findAll(pattern);
    }

    @Override
    public void close() {
        server.stop();
    }

    private void installStubs() {
        server.stubFor(post(urlEqualTo(MESSAGES)).atPriority(10)
                .willReturn(json(400, """
                        {"error":"MISSING_IDEMPOTENCY_KEY"}""")));

        server.stubFor(post(urlEqualTo(MESSAGES)).atPriority(5)
                .withHeader("Idempotency-Key", matching(".+"))
                .willReturn(json(202, """
                        {"messageId":"sms_{{request.headers.Idempotency-Key}}","status":"QUEUED"}""")));

        server.stubFor(forCustomer(FLAKY)
                .inScenario("flaky sms").whenScenarioStateIs(STARTED).willSetStateTo("recovered")
                .willReturn(json(503, """
                        {"error":"SERVICE_UNAVAILABLE"}""")));

        server.stubFor(forCustomer(DOWN)
                .willReturn(json(503, """
                        {"error":"SERVICE_UNAVAILABLE"}""")));

        server.stubFor(forCustomer(REJECTED)
                .willReturn(json(400, """
                        {"error":"INVALID_PHONE_NUMBER"}""")));
    }

    private static MappingBuilder forCustomer(String customerName) {
        return post(urlEqualTo(MESSAGES)).atPriority(1)
                .withRequestBody(matchingJsonPath("$.text", containing("Hi " + customerName + ":")));
    }

    private static ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }
}
