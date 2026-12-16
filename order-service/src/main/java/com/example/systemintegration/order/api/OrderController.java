package com.example.systemintegration.order.api;

import com.example.systemintegration.order.OrderQueries;
import com.example.systemintegration.order.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * Integration style #1: synchronous request/response over HTTP.
 * <p>
 * Step 10: the annotations only add words (summaries, status codes) to the OpenAPI document; paths, parameters and
 * schemas come from the Spring MVC mappings and the Java types themselves.
 * operationIds are set by hand: client generators turn them into method names, so renaming a Java method must
 * not rename them (that would break generated clients without changing the HTTP API).
 */
@Tag(name = "Orders", description = "Place, read and cancel orders")
@RestController
@RequestMapping(path = "/api/orders", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;
    private final OrderQueries orderQueries;

    @Operation(operationId = "createOrder", summary = "Place an order",
            description = "Starts the saga: the order is CREATED, then CONFIRMED or REJECTED asynchronously.")
    @ApiResponse(responseCode = "201", description = "Accepted; Location points at the new order", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Invalid request (see the validation errors)", content = @Content)
    @PostMapping
    public ResponseEntity<OrderResponse> create(@Valid @RequestBody CreateOrderRequest request) {
        OrderResponse created = OrderResponse.from(orderService.create(request));
        return ResponseEntity.created(URI.create("/api/orders/" + created.id())).body(created);
    }

    /** Step 7: served from the Redis cache when possible (see OrderQueries). */
    @Operation(operationId = "getOrder", summary = "Read one order")
    @ApiResponse(responseCode = "200", description = "The order", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "No such order", content = @Content)
    @GetMapping("/{id}")
    public OrderResponse get(@PathVariable Long id) {
        return orderQueries.find(id);
    }

    /** Step 4: compensation. 200 for CONFIRMED (or already CANCELLED) orders, 409 otherwise. */
    @Operation(operationId = "cancelOrder", summary = "Cancel a confirmed order",
            description = "Compensation: releases the stock. Cancelling a CANCELLED order again is a no-op (idempotent).")
    @ApiResponse(responseCode = "200", description = "The cancelled order", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "No such order", content = @Content)
    @ApiResponse(responseCode = "409", description = "The order is not CONFIRMED (still in progress, or rejected)",
            content = @Content)
    @PostMapping("/{id}/cancel")
    public OrderResponse cancel(@PathVariable Long id) {
        return OrderResponse.from(orderService.cancel(id));
    }

    @Operation(operationId = "listOrders", summary = "List all orders")
    @GetMapping
    public List<OrderResponse> list() {
        return orderService.list().stream().map(OrderResponse::from).toList();
    }
}
