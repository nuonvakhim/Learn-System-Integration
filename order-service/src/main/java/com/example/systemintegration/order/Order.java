package com.example.systemintegration.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "orders") // "order" is a reserved SQL word
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // JPA needs a no-arg constructor
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String customerName;

    @Column(nullable = false)
    private String product;

    @Column(nullable = false)
    private int quantity;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal totalPrice;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Column(nullable = false)
    private Instant createdAt;

    private String rejectionReason; // why inventory or the payment gateway said no (e.g. OUT_OF_STOCK)

    private String paymentId;       // Step 5: the gateway's charge id, once the payment is approved

    private String externalRef;     // Step 8: the partner's id, for an order imported from a CSV file (null via the API)

    public Order(String customerName, String product, int quantity, BigDecimal totalPrice) {
        this.customerName = customerName;
        this.product = product;
        this.quantity = quantity;
        this.totalPrice = totalPrice;
        this.status = OrderStatus.CREATED;
        this.createdAt = Instant.now();
    }

    /** Step 8: an order that arrived in a partner's CSV file. {@code externalRef} is unique (V6 migration). */
    public static Order imported(String externalRef, String customerName, String product, int quantity,
                                 BigDecimal totalPrice) {
        Order order = new Order(customerName, product, quantity, totalPrice);
        order.externalRef = externalRef;
        return order;
    }

    /** Inventory reserved the stock; next the customer is charged. */
    public void awaitPayment() {
        requireStatus("moved to payment", OrderStatus.CREATED);
        this.status = OrderStatus.PAYMENT_PENDING;
    }

    /** The payment gateway approved the charge. */
    public void confirm(String paymentId) {
        requireStatus("confirmed", OrderStatus.PAYMENT_PENDING);
        this.status = OrderStatus.CONFIRMED;
        this.paymentId = paymentId;
    }

    /** Inventory could not reserve the stock, or the payment gateway declined the charge. */
    public void reject(String reason) {
        requireStatus("rejected", OrderStatus.CREATED, OrderStatus.PAYMENT_PENDING);
        this.status = OrderStatus.REJECTED;
        this.rejectionReason = reason;
    }

    /** Customer cancels a confirmed order. The reserved stock must be given back (compensation). */
    public void cancel() {
        requireStatus("cancelled", OrderStatus.CONFIRMED);
        this.status = OrderStatus.CANCELLED;
    }

    /** The key that makes retried charges for this order safe: the same order always sends the same key. */
    public String paymentIdempotencyKey() {
        return "order-" + id;
    }

    private void requireStatus(String action, OrderStatus... allowed) {
        for (OrderStatus candidate : allowed) {
            if (status == candidate) {
                return;
            }
        }
        throw new IllegalStateException("Order " + id + " cannot be " + action + " from status " + status);
    }
}
