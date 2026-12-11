package com.example.systemintegration.order;

import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.api.OrderNotFoundException;
import com.example.systemintegration.order.messaging.OrderCreatedEvent;
import com.example.systemintegration.order.messaging.OrderEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderEventPublisher eventPublisher;

    @Transactional
    public Order create(CreateOrderRequest request) {
        BigDecimal total = request.unitPrice().multiply(BigDecimal.valueOf(request.quantity()));
        Order order = orderRepository.save(
                new Order(request.customerName(), request.product(), request.quantity(), total));
        log.info("Order {} saved with status {}", order.getId(), order.getStatus());

        // NOTE (learning point): this is a "dual write" — DB commit and broker publish are not atomic.
        // If the app crashes between them, the event is lost (or sent for a rolled-back order).
        // Step 3 of the guide fixes this with the Transactional Outbox pattern.
        eventPublisher.publish(OrderCreatedEvent.from(order));
        return order;
    }

    @Transactional
    public void confirm(Long orderId) {
        Order order = get(orderId);
        if (order.getStatus() == OrderStatus.CONFIRMED) {
            // Idempotency: brokers deliver "at least once", so the same event can arrive twice.
            log.info("Order {} already confirmed, ignoring duplicate event", orderId);
            return;
        }
        order.confirm();
        log.info("Order {} confirmed", orderId);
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
