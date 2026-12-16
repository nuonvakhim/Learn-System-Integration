package com.example.systemintegration.order.payment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The gateway's answer to a successful charge. Tolerant reader: the gateway may add fields at any time. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChargeResponse(String chargeId, String status) {
}
