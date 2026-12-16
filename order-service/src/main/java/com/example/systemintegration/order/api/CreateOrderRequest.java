package com.example.systemintegration.order.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/** Step 10: the bean-validation constraints become part of the OpenAPI schema (required, minimum, minLength). */
public record CreateOrderRequest(
        @Schema(example = "Dara") @NotBlank String customerName,
        @Schema(example = "Keyboard") @NotBlank String product,
        @Schema(example = "2", requiredMode = Schema.RequiredMode.REQUIRED) @Min(1) int quantity,
        @Schema(example = "25.50", description = "Price of one item, in USD") @NotNull @DecimalMin("0.01") BigDecimal unitPrice
) {
}
