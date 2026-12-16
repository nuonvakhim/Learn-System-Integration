package com.example.systemintegration.inventory;

import com.example.systemintegration.inventory.messaging.InventoryEventPublisher;
import com.example.systemintegration.inventory.messaging.OrderCancelledEvent;
import com.example.systemintegration.inventory.messaging.OrderCreatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Step 4: inventory's side of the "place order" saga.
 * Each handler runs in ONE local transaction: stock change + reservation row + outbox event commit together.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryService {

    public static final String OUT_OF_STOCK = "OUT_OF_STOCK";
    public static final String UNKNOWN_PRODUCT = "UNKNOWN_PRODUCT";

    private final ProductStockRepository stock;
    private final StockReservationRepository reservations;
    private final InventoryEventPublisher events;

    @Transactional
    public void reserve(OrderCreatedEvent order) {
        // Idempotency: at-least-once delivery means this order may arrive again. Its decision is already
        // recorded (and its answer is already in the outbox), so do nothing.
        if (reservations.existsById(order.orderId())) {
            log.info("Order {} already handled, ignoring duplicate OrderCreated (eventId={})",
                    order.orderId(), order.eventId());
            return;
        }

        if (stock.reserve(order.product(), order.quantity()) == 1) {
            reservations.save(StockReservation.reserved(order.orderId(), order.product(), order.quantity()));
            events.stockReserved(order.orderId(), order.product(), order.quantity());
            log.info("Reserved {} x {} for order {}", order.quantity(), order.product(), order.orderId());
        } else {
            String reason = stock.existsById(order.product()) ? OUT_OF_STOCK : UNKNOWN_PRODUCT;
            reservations.save(StockReservation.rejected(order.orderId(), order.product(), order.quantity(), reason));
            events.stockRejected(order.orderId(), order.product(), order.quantity(), reason);
            log.info("Rejected order {} ({} x {}): {}", order.orderId(), order.quantity(), order.product(), reason);
        }
    }

    /** Compensating action: give back the stock of a cancelled order. Safe to receive twice. */
    @Transactional
    public void release(OrderCancelledEvent cancelled) {
        reservations.findById(cancelled.orderId()).ifPresentOrElse(reservation -> {
            if (reservation.getStatus() != StockReservation.Status.RESERVED) {
                log.info("Order {} reservation is {}, nothing to release", cancelled.orderId(), reservation.getStatus());
                return;
            }
            reservation.release();
            stock.release(reservation.getProduct(), reservation.getQuantity());
            log.info("Released {} x {} for cancelled order {}",
                    reservation.getQuantity(), reservation.getProduct(), cancelled.orderId());
        }, () -> log.warn("OrderCancelled for unknown order {}, nothing to release", cancelled.orderId()));
    }

    @Transactional(readOnly = true)
    public List<ProductStock> listStock() {
        return stock.findAll();
    }

    @Transactional(readOnly = true)
    public Optional<ProductStock> findStock(String product) {
        return stock.findById(product);
    }
}
