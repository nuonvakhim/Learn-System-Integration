package com.example.systemintegration.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** Inventory's decision for one order. The order id is the primary key, which makes reserving idempotent. */
@Entity
@Table(name = "stock_reservation")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StockReservation {

    public enum Status { RESERVED, REJECTED, RELEASED }

    @Id
    private Long orderId;

    @Column(nullable = false)
    private String product;

    @Column(nullable = false)
    private int quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    private String reason;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private StockReservation(Long orderId, String product, int quantity, Status status, String reason) {
        this.orderId = orderId;
        this.product = product;
        this.quantity = quantity;
        this.status = status;
        this.reason = reason;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    static StockReservation reserved(Long orderId, String product, int quantity) {
        return new StockReservation(orderId, product, quantity, Status.RESERVED, null);
    }

    static StockReservation rejected(Long orderId, String product, int quantity, String reason) {
        return new StockReservation(orderId, product, quantity, Status.REJECTED, reason);
    }

    /** Compensation: the order was cancelled, so the stock goes back. */
    void release() {
        if (status != Status.RESERVED) {
            throw new IllegalStateException("Reservation for order " + orderId + " is " + status + ", not RESERVED");
        }
        this.status = Status.RELEASED;
        this.updatedAt = Instant.now();
    }
}
