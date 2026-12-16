package com.example.systemintegration.order.batch;

import com.example.systemintegration.order.api.CreateOrderRequest;

/** Step 8: a CSV line that passed validation and was not imported before: ready to be written. */
public record ImportedOrder(ImportedOrderLine line, CreateOrderRequest request) {

    public String externalRef() {
        return line.externalRef();
    }
}
