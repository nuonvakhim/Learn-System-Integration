package com.example.systemintegration.inventory.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Inventory's own copy of order-service's "order.created" contract: only the fields inventory needs
 * (<b>tolerant reader</b>). Order-service also sends customerName, totalPrice, ... and we ignore them, so it can
 * add fields freely. There is no shared "events" jar on purpose: that would force both services to upgrade
 * together.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderCreatedEvent(String eventId, Long orderId, String product, int quantity) {
}
