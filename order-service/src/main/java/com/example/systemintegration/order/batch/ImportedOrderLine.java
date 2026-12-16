package com.example.systemintegration.order.batch;

import com.example.systemintegration.order.api.CreateOrderRequest;

import java.math.BigDecimal;

/**
 * Step 8: one line of a partner's CSV file, as read (not yet validated).
 * <pre>
 * external_ref,customer_name,product,quantity,unit_price
 * MP-1001,Dara,Keyboard,2,25.00
 * </pre>
 *
 * @param lineNumber the line in the file, header included: what a person sees in an editor
 * @param rawLine    the line as it was, kept for the rejects table
 */
public record ImportedOrderLine(
        int lineNumber,
        String externalRef,
        String customerName,
        String product,
        int quantity,
        BigDecimal unitPrice,
        String rawLine
) {
    /** The same request the REST API takes, so an imported order passes the same validation rules. */
    CreateOrderRequest toRequest() {
        return new CreateOrderRequest(customerName, product, quantity, unitPrice);
    }
}
