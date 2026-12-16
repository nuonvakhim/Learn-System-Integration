package com.example.systemintegration.order.payment;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;

/**
 * Step 5: a fake external payment gateway, built with WireMock (a real HTTP server that answers from stubs).
 * The customer name in the charge decides how it behaves, so you can provoke each failure on purpose:
 *
 * <table>
 *   <tr><th>customerName</th><th>gateway answers</th><th>order-service should</th></tr>
 *   <tr><td>(anything else)</td><td>201 APPROVED, chargeId = "ch_" + Idempotency-Key</td><td>confirm the order</td></tr>
 *   <tr><td>{@value #DECLINED}</td><td>402 INSUFFICIENT_FUNDS</td><td>reject the order, release the stock</td></tr>
 *   <tr><td>{@value #FLAKY}</td><td>503 once, then 201 (per reset)</td><td>retry and confirm</td></tr>
 *   <tr><td>{@value #SLOW}</td><td>201, but after 3 s (read timeout is 2 s)</td><td>time out, retry, give up</td></tr>
 *   <tr><td>{@value #DOWN}</td><td>503 every time</td><td>give up after retries, open the circuit</td></tr>
 *   <tr><td>{@value #BAD_REQUEST}</td><td>400</td><td>no retry, straight to the DLQ</td></tr>
 * </table>
 *
 * A request without an Idempotency-Key header gets 400, as a strict real gateway would answer.
 *
 * <p>It lives in {@code src/testFixtures} (Gradle {@code java-test-fixtures}) so both order-service's tests and
 * system-tests can use it, without it ever being part of the production jar.
 */
public final class FakePaymentGateway implements AutoCloseable {

    public static final String DECLINED = "declined";
    public static final String FLAKY = "flaky-pay";
    public static final String SLOW = "slow-pay";
    public static final String DOWN = "gateway-down";
    public static final String BAD_REQUEST = "bad-request";

    static final String CHARGES = "/v1/charges";
    static final int SLOW_RESPONSE_MS = 3_000;

    private final WireMockServer server;

    private FakePaymentGateway(int port) {
        // globalTemplating: response bodies may use {{request...}} placeholders
        this.server = new WireMockServer(options().port(port).globalTemplating(true));
    }

    /** @param port 0 for a random free port */
    public static FakePaymentGateway start(int port) {
        FakePaymentGateway gateway = new FakePaymentGateway(port);
        gateway.server.start();
        gateway.installStubs();
        return gateway;
    }

    public String baseUrl() {
        return server.baseUrl();
    }

    /** Forget recorded requests and restart scenarios (e.g. {@value #FLAKY} fails once again). */
    public void reset() {
        server.resetAll();
        installStubs();
    }

    /** Every charge attempt for one payment reference (e.g. "order-42"), oldest first. */
    public List<LoggedRequest> chargeAttempts(String reference) {
        RequestPatternBuilder pattern = postRequestedFor(urlEqualTo(CHARGES))
                .withRequestBody(matchingJsonPath("$.reference", equalTo(reference)));
        return server.findAll(pattern);
    }

    @Override
    public void close() {
        server.stop();
    }

    private void installStubs() {
        // Lower priority number = checked first.
        server.stubFor(post(urlEqualTo(CHARGES)).atPriority(10)
                .willReturn(json(400, """
                        {"error":"MISSING_IDEMPOTENCY_KEY"}""")));

        server.stubFor(post(urlEqualTo(CHARGES)).atPriority(5)
                .withHeader("Idempotency-Key", matching(".+"))
                .willReturn(approved()));

        server.stubFor(forCustomer(DECLINED)
                .willReturn(json(402, """
                        {"status":"DECLINED","reason":"INSUFFICIENT_FUNDS"}""")));

        server.stubFor(forCustomer(FLAKY)
                .inScenario("flaky gateway").whenScenarioStateIs(STARTED).willSetStateTo("recovered")
                .willReturn(json(503, """
                        {"error":"SERVICE_UNAVAILABLE"}""")));
        // in state "recovered" the stub above no longer matches, so the default (approved) answers

        server.stubFor(forCustomer(SLOW)
                .willReturn(approved().withFixedDelay(SLOW_RESPONSE_MS)));

        server.stubFor(forCustomer(DOWN)
                .willReturn(json(503, """
                        {"error":"SERVICE_UNAVAILABLE"}""")));

        server.stubFor(forCustomer(BAD_REQUEST)
                .willReturn(json(400, """
                        {"error":"INVALID_CUSTOMER"}""")));
    }

    private static MappingBuilder forCustomer(String customerName) {
        return post(urlEqualTo(CHARGES)).atPriority(1)
                .withRequestBody(matchingJsonPath("$.customerName", equalTo(customerName)));
    }

    private static ResponseDefinitionBuilder approved() {
        // Same Idempotency-Key → same chargeId: a real gateway returns the first charge for a repeated key.
        return json(201, """
                {"chargeId":"ch_{{request.headers.Idempotency-Key}}","status":"APPROVED"}""");
    }

    private static ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }
}
