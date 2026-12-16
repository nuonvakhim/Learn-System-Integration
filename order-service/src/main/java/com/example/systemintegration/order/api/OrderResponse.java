package com.example.systemintegration.order.api;

import com.example.systemintegration.order.Order;
import com.example.systemintegration.order.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;

import static io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED;

/**
 * Step 10: in a response, "required" is a promise to the client: this field is always there. Breaking that promise
 * later (making it optional) is a breaking change, so only fields that really are always set are REQUIRED.
 */
public record OrderResponse(
        @Schema(requiredMode = REQUIRED) Long id,
        @Schema(requiredMode = REQUIRED) String customerName,
        @Schema(requiredMode = REQUIRED) String product,
        @Schema(requiredMode = REQUIRED) int quantity,
        @Schema(requiredMode = REQUIRED, description = "In USD") BigDecimal totalPrice,
        @Schema(requiredMode = REQUIRED, description = "CREATED and PAYMENT_PENDING are temporary; the others are final")
        OrderStatus status,
        @Schema(description = "Only when REJECTED") String rejectionReason,
        @Schema(description = "Only once paid") String paymentId,
        @Schema(requiredMode = REQUIRED) Instant createdAt
) {
    public static OrderResponse from(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getCustomerName(),
                order.getProduct(),
                order.getQuantity(),
                order.getTotalPrice(),
                order.getStatus(),
                order.getRejectionReason(),
                order.getPaymentId(),
                order.getCreatedAt());
    }
}
