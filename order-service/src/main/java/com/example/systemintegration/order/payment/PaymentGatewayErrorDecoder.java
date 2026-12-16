package com.example.systemintegration.order.payment;

import com.example.systemintegration.order.payment.PaymentExceptions.PaymentDeclinedException;
import com.example.systemintegration.order.payment.PaymentExceptions.TransientGatewayException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import feign.Response;
import feign.Util;
import feign.codec.ErrorDecoder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

/**
 * Step 5: maps the gateway's HTTP status codes to "what should the caller do?". See {@link PaymentExceptions}.
 * Timeouts and refused connections never reach this class: Feign throws {@code feign.RetryableException} for them.
 */
class PaymentGatewayErrorDecoder implements ErrorDecoder {

    private static final int MAX_BODY_CHARS = 500; // a broken gateway can send a huge HTML error page

    private final JsonMapper json;

    PaymentGatewayErrorDecoder(JsonMapper json) {
        this.json = json;
    }

    @Override
    public Exception decode(String methodKey, Response response) {
        int status = response.status();
        String body = readBody(response);
        if (status == 402) {
            return new PaymentDeclinedException(declineReason(body));
        }
        if (status == 408 || status == 429 || status >= 500) {
            return new TransientGatewayException(status, body);
        }
        return new PaymentRequestRejectedException(status, body);
    }

    private String declineReason(String body) {
        try {
            DeclineBody decline = json.readValue(body, DeclineBody.class);
            return decline.reason() != null ? decline.reason() : "UNKNOWN";
        } catch (JacksonException e) {
            return "UNKNOWN"; // still a decline: the status code is the contract, the body is a bonus
        }
    }

    private static String readBody(Response response) {
        if (response.body() == null) {
            return "";
        }
        try (Reader reader = response.body().asReader(StandardCharsets.UTF_8)) {
            String body = Util.toString(reader);
            return body.length() > MAX_BODY_CHARS ? body.substring(0, MAX_BODY_CHARS) + "..." : body;
        } catch (IOException e) {
            return "";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DeclineBody(String status, String reason) {
    }
}
