package com.example.systemintegration.order.messaging;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Order-service's own copy of inventory's "stock.reserved" contract. There is deliberately no shared events jar:
 * each service declares only the fields it reads (<b>tolerant reader</b>), so inventory can add fields
 * without breaking or redeploying us.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StockReservedEvent(String eventId, Long orderId) {
}
