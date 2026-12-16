package com.example.systemintegration.order.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Order-service's copy of inventory's "stock.rejected" contract (tolerant reader, see {@link StockReservedEvent}). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StockRejectedEvent(String eventId, Long orderId, String reason) {
}
