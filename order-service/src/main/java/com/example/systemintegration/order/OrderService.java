package com.example.systemintegration.order;

import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.api.OrderCannotBeCancelledException;
import com.example.systemintegration.order.api.OrderNotFoundException;
import com.example.systemintegration.order.cache.OrderCacheConfiguration;
import com.example.systemintegration.order.messaging.OrderCancelledEvent;
import com.example.systemintegration.order.messaging.OrderConfirmedEvent;
import com.example.systemintegration.order.messaging.OrderCreatedEvent;
import com.example.systemintegration.order.messaging.OrderEventPublisher;
import com.example.systemintegration.order.messaging.OrderRejectedEvent;
import com.example.systemintegration.order.payment.PaymentResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * Step 4: the order side of a <b>choreography saga</b>. There is no central coordinator: each service reacts to
 * the other's events.
 * <ol>
 *   <li>{@link #create}: save the order (CREATED) and publish OrderCreated.</li>
 *   <li>Inventory answers with StockReserved or StockRejected ({@link #onStockRejected}).</li>
 *   <li>Step 5: on StockReserved the customer is charged ({@link #beginPayment}, the gateway call,
 *       {@link #completePayment}; see {@link OrderPaymentStep}). A declined payment compensates the reservation.</li>
 *   <li>{@link #cancel}: compensation. Undo a completed saga by publishing OrderCancelled; inventory releases the stock.</li>
 *   <li>Step 6: the outcome is published too (order.confirmed, order.rejected), for notification-service.</li>
 *   <li>Step 7: every method that changes an order evicts it from the Redis cache ({@link OrderQueries}).</li>
 *   <li>Step 8: orders can also arrive in bulk, from a partner's CSV file ({@link #importOrder}).</li>
 *   <li>Step 9: business metrics (orders created, status changes) are counted after commit ({@link OrderMetrics}).</li>
 * </ol>
 * Every event handler is <b>idempotent</b> (at-least-once delivery) and tolerates events that no longer
 * apply, e.g. a late duplicate.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderEventPublisher eventPublisher;
    private final OrderMetrics metrics; // Step 9

    @Transactional
    public Order create(CreateOrderRequest request) {
        BigDecimal total = request.unitPrice().multiply(BigDecimal.valueOf(request.quantity()));
        Order order = orderRepository.save(
                new Order(request.customerName(), request.product(), request.quantity(), total));
        log.info("Order {} saved with status {}", order.getId(), order.getStatus());
        metrics.created("api");

        // Step 3 (Transactional Outbox): this writes the event to the outbox table in the SAME transaction
        // as the order, so both are saved or neither is. OutboxRelay sends it to RabbitMQ afterwards.
        eventPublisher.publish(OrderCreatedEvent.from(order));
        return order;
    }

    /**
     * Step 8: an order from a partner's CSV file, written by the batch job ({@code batch.ImportedOrderWriter}).
     * It joins the same saga as an API order: same OrderCreated event, through the same outbox.
     * <p>
     * It runs inside the <b>chunk transaction</b> (MANDATORY: never on its own), so a whole chunk of orders and
     * their outbox rows commit together, with the job's progress. {@code saveAndFlush} sends the INSERT now, so a
     * duplicate {@code external_ref} fails here, inside the writer, where Spring Batch can skip that one item.
     * Without the flush it would fail at commit time, outside the skip logic, and fail the whole step.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Order importOrder(String externalRef, CreateOrderRequest request) {
        BigDecimal total = request.unitPrice().multiply(BigDecimal.valueOf(request.quantity()));
        Order order = orderRepository.saveAndFlush(Order.imported(
                externalRef, request.customerName(), request.product(), request.quantity(), total));
        eventPublisher.publish(OrderCreatedEvent.from(order));
        log.debug("Order {} imported from partner order {}", order.getId(), externalRef);
        metrics.created("import");
        return order;
    }

    /**
     * Step 5, part 1 of paying (short transaction): stock is reserved, so the order now waits for its payment.
     *
     * @return the order if a charge must be attempted, empty if the order is already past that point
     *         (a duplicate StockReserved).
     */
    @Transactional
    @CacheEvict(cacheNames = OrderCacheConfiguration.ORDERS, key = "#orderId") // Step 7: the status changes
    public Optional<Order> beginPayment(Long orderId) {
        Order order = get(orderId);
        switch (order.getStatus()) {
            case CREATED -> {
                order.awaitPayment();
                log.info("Order {}: stock reserved, charging the customer", orderId);
                return Optional.of(order);
            }
            case PAYMENT_PENDING -> {
                // A redelivered StockReserved after a failed or interrupted attempt. Charging again is safe because
                // the idempotency key is the same: the gateway returns the first charge instead of a second one.
                log.info("Order {} is still PAYMENT_PENDING, charging again with the same idempotency key", orderId);
                return Optional.of(order);
            }
            default -> {
                log.info("Order {} is {}, ignoring duplicate StockReserved", orderId, order.getStatus());
                return Optional.empty();
            }
        }
    }

    /**
     * Step 5, part 2 of paying (short transaction): record the gateway's answer. A decline <b>compensates</b> the
     * step that already succeeded (the stock reservation) by publishing OrderCancelled, in the same transaction.
     */
    @Transactional
    @CacheEvict(cacheNames = OrderCacheConfiguration.ORDERS, key = "#orderId") // Step 7: the status changes
    public void completePayment(Long orderId, PaymentResult result) {
        Order order = get(orderId);
        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            log.info("Order {} is {}, ignoring payment result {}", orderId, order.getStatus(), result);
            return;
        }
        switch (result) {
            case PaymentResult.Approved approved -> {
                order.confirm(approved.chargeId());
                eventPublisher.publish(OrderConfirmedEvent.from(order)); // Step 6: notification-service tells the customer
                metrics.statusChanged(OrderStatus.CONFIRMED);
                log.info("Order {} confirmed: payment {} approved", orderId, approved.chargeId());
            }
            case PaymentResult.Declined declined -> {
                order.reject("PAYMENT_DECLINED: " + declined.reason());
                eventPublisher.publish(OrderCancelledEvent.of(order, "PAYMENT_DECLINED"));
                eventPublisher.publish(OrderRejectedEvent.from(order)); // Step 6: the outcome, for the customer
                metrics.statusChanged(OrderStatus.REJECTED);
                log.info("Order {} rejected: payment declined ({}), stock release requested", orderId, declined.reason());
            }
        }
    }

    @Transactional
    @CacheEvict(cacheNames = OrderCacheConfiguration.ORDERS, key = "#orderId") // Step 7: the status changes
    public void onStockRejected(Long orderId, String reason) {
        Order order = get(orderId);
        switch (order.getStatus()) {
            case CREATED -> {
                order.reject(reason);
                eventPublisher.publish(OrderRejectedEvent.from(order)); // Step 6
                metrics.statusChanged(OrderStatus.REJECTED);
                log.info("Order {} rejected: {}", orderId, reason);
            }
            case REJECTED -> log.info("Order {} already rejected, ignoring duplicate StockRejected", orderId);
            default -> log.warn("Order {} is {}, ignoring StockRejected", orderId, order.getStatus());
        }
    }

    /**
     * Only CONFIRMED orders can be cancelled. That keeps the events in a safe order: inventory always sees
     * OrderCreated (and has reserved) before OrderCancelled. Cancelling a CREATED order would let OrderCancelled
     * overtake OrderCreated; see the guide's "think about it" question.
     */
    @Transactional
    @CacheEvict(cacheNames = OrderCacheConfiguration.ORDERS, key = "#orderId") // Step 7: the status changes
    public Order cancel(Long orderId) {
        Order order = get(orderId);
        if (order.getStatus() == OrderStatus.CANCELLED) {
            return order; // idempotent: cancelling twice is not an error
        }
        if (order.getStatus() != OrderStatus.CONFIRMED) {
            throw new OrderCannotBeCancelledException(orderId, order.getStatus());
        }
        order.cancel();
        eventPublisher.publish(OrderCancelledEvent.of(order, "CUSTOMER_REQUEST")); // same transaction (outbox)
        metrics.statusChanged(OrderStatus.CANCELLED);
        log.info("Order {} cancelled, stock release requested", orderId);
        return order;
    }

    @Transactional(readOnly = true)
    public Order get(Long id) {
        return orderRepository.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public List<Order> list() {
        return orderRepository.findAll();
    }
}
