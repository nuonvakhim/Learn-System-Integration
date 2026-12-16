package com.example.systemintegration.order;

import com.example.systemintegration.order.api.OrderNotFoundException;
import com.example.systemintegration.order.api.OrderResponse;
import com.example.systemintegration.order.cache.OrderCacheConfiguration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Step 7: the read side of orders, cached in Redis (see {@link OrderCacheConfiguration}).
 *
 * <p>A separate bean from {@link OrderService} on purpose. {@code @Cacheable} works through a Spring proxy, so a
 * call from inside the same bean would skip the cache. And OrderService's own {@code get()} must keep returning
 * a managed entity from the database, because the saga changes the order it loads.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderQueries {

    private final OrderRepository orderRepository;

    /**
     * Cache miss: this method runs and its result is stored. Cache hit: it doesn't run at all. Exceptions aren't cached.
     * <p>
     * Step 9: <b>pending orders are not cached</b> ({@code unless}). Found by the end-to-end test and the trace-correlated
     * logs: a GET read the order (PAYMENT_PENDING) while the payment's transaction was committing, the commit evicted
     * the key, and THEN the GET put its old value back, for the whole TTL:
     * <pre>
     *   GET:     load PAYMENT_PENDING ─────────────────────────────▶ put PAYMENT_PENDING   (stale for 10 min)
     *   payment:          ... confirm ─▶ COMMIT ─▶ evict (nothing there yet)
     * </pre>
     * The race needs a status change during the read, and pending statuses are exactly the ones that change within
     * milliseconds. Caching them saved almost nothing anyway: clients poll them, and they change while being polled.
     */
    @Cacheable(cacheNames = OrderCacheConfiguration.ORDERS, key = "#id", unless = "#result.status().isPending()")
    @Transactional(readOnly = true)
    public OrderResponse find(Long id) {
        log.info("Order {} not in the cache, loading it from the database", id);
        return orderRepository.findById(id).map(OrderResponse::from).orElseThrow(() -> new OrderNotFoundException(id));
    }
}
