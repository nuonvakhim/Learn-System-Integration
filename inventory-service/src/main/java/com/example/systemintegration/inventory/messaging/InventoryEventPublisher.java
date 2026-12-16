package com.example.systemintegration.inventory.messaging;

import com.example.systemintegration.outbox.Outbox;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Inventory's answers go through the outbox too: the stock change and the event commit together. */
@Component
@RequiredArgsConstructor
public class InventoryEventPublisher {

    static final String AGGREGATE_TYPE = "StockReservation";

    private final Outbox outbox;

    public void stockReserved(Long orderId, String product, int quantity) {
        StockReservedEvent event = StockReservedEvent.of(orderId, product, quantity);
        outbox.append(UUID.fromString(event.eventId()), AGGREGATE_TYPE, String.valueOf(orderId),
                RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, event);
    }

    public void stockRejected(Long orderId, String product, int quantity, String reason) {
        StockRejectedEvent event = StockRejectedEvent.of(orderId, product, quantity, reason);
        outbox.append(UUID.fromString(event.eventId()), AGGREGATE_TYPE, String.valueOf(orderId),
                RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_REJECTED_KEY, event);
    }
}
