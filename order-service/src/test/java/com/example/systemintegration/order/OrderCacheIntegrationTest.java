package com.example.systemintegration.order;

import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.cache.OrderCacheConfiguration;
import com.example.systemintegration.order.messaging.RabbitConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static com.example.systemintegration.order.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 7: {@code GET /api/orders/{id}} is cached in Redis (cache-aside), and every status change evicts it.
 * We look straight into Redis to see what the cache holds.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OrderCacheIntegrationTest {

    @Autowired
    OrderService orderService;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    RabbitTemplate rabbit;

    @Test
    void firstGetLoadsFromTheDatabase_andPutsTheResponseInRedis_asJsonWithATtl() {
        Order order = settled("Dara");
        assertThat(redis.hasKey(cacheKey(order))).isFalse(); // changing it doesn't fill the cache

        assertThat(mvc.get().uri("/api/orders/{id}", order.getId())).hasStatusOk();

        assertThat(redis.opsForValue().get(cacheKey(order)))
                .contains("\"customerName\":\"Dara\"").contains("\"status\":\"REJECTED\"");
        Long ttlSeconds = redis.getExpire(cacheKey(order));
        assertThat(ttlSeconds).isPositive().isLessThanOrEqualTo(OrderCacheConfiguration.ORDERS_TTL.toSeconds());
    }

    @Test
    void aCacheHitDoesNotReadTheDatabase_soAWriteThatBypassesTheServiceIsNotSeen() {
        Order order = settled("Dara");
        getStatus(order); // now cached

        // A write that doesn't go through OrderService (a script, another app, a DBA): nobody evicts.
        jdbc.update("update orders set customer_name = 'Changed in SQL' where id = ?", order.getId());

        assertThat(mvc.get().uri("/api/orders/{id}", order.getId()))
                .bodyJson().extractingPath("$.customerName").isEqualTo("Dara"); // stale, until the TTL or an eviction

        redis.delete(cacheKey(order));
        assertThat(mvc.get().uri("/api/orders/{id}", order.getId()))
                .bodyJson().extractingPath("$.customerName").isEqualTo("Changed in SQL");
    }

    @Test
    void everyStatusChange_evictsTheCachedOrder() {
        Order order = create("Dara");
        assertThat(getStatus(order)).isEqualTo("CREATED");
        assertThat(redis.hasKey(cacheKey(order))).isFalse(); // Step 9: pending, so not cached (see OrderQueries)

        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_RESERVED_KEY, """
                {"eventId":"%s","orderId":%d}
                """.formatted(UUID.randomUUID(), order.getId()));

        // The saga moves it to PAYMENT_PENDING, then CONFIRMED, in other threads. Each step evicts; without that,
        // this would answer CREATED for the next 10 minutes.
        await().atMost(Duration.ofSeconds(10)).until(() -> "CONFIRMED".equals(getStatus(order)));

        assertThat(mvc.post().uri("/api/orders/{id}/cancel", order.getId())).hasStatusOk();
        // Evicted after the cancel transaction committed, before the response was sent: the next GET is fresh.
        assertThat(getStatus(order)).isEqualTo("CANCELLED");
    }

    /** Step 9: CREATED and PAYMENT_PENDING change within moments, from other threads: caching them invites a race. */
    @Test
    void aPendingOrderIsNeverCached() {
        Order order = create("Dara");

        assertThat(getStatus(order)).isEqualTo("CREATED");
        assertThat(getStatus(order)).isEqualTo("CREATED");

        assertThat(redis.hasKey(cacheKey(order))).isFalse();
    }

    @Test
    void anUnknownOrderIs404_andNothingIsCached() {
        long unknown = 999_999_999L;

        assertThat(mvc.get().uri("/api/orders/{id}", unknown)).hasStatus(HttpStatus.NOT_FOUND);

        assertThat(redis.hasKey(OrderCacheConfiguration.KEY_PREFIX + "orders::" + unknown)).isFalse();
    }

    private Order create(String customerName) {
        return orderService.create(new CreateOrderRequest(customerName, "Keyboard", 1, new BigDecimal("10.00")));
    }

    /** An order in a final state, without the payment gateway: inventory (played by the test) has no stock. */
    private Order settled(String customerName) {
        Order order = create(customerName);
        publishJson(rabbit, RabbitConfig.INVENTORY_EXCHANGE, RabbitConfig.STOCK_REJECTED_KEY, """
                {"eventId":"%s","orderId":%d,"reason":"OUT_OF_STOCK"}
                """.formatted(UUID.randomUUID(), order.getId()));
        await().atMost(Duration.ofSeconds(10))
                .until(() -> orderService.get(order.getId()).getStatus() == OrderStatus.REJECTED);
        return order;
    }

    private String getStatus(Order order) {
        try {
            String body = mvc.get().uri("/api/orders/{id}", order.getId()).exchange().getResponse().getContentAsString();
            return body.replaceAll(".*\"status\":\"([A-Z_]+)\".*", "$1");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String cacheKey(Order order) {
        return OrderCacheConfiguration.KEY_PREFIX + OrderCacheConfiguration.ORDERS + "::" + order.getId();
    }
}
