package com.example.systemintegration.inventory.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Inventory's copy of order-service's "order.cancelled" contract (tolerant reader). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderCancelledEvent(String eventId, Long orderId) {
}
