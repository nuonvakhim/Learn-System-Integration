package com.example.systemintegration.order.api;

import com.example.systemintegration.order.OrderStatus;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.CONFLICT)
public class OrderCannotBeCancelledException extends RuntimeException {
    public OrderCannotBeCancelledException(Long id, OrderStatus status) {
        super("Order " + id + " cannot be cancelled in status " + status + " (only CONFIRMED orders can)");
    }
}
