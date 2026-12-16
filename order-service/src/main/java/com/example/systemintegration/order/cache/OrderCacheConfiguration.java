package com.example.systemintegration.order.cache;

import com.example.systemintegration.order.api.OrderResponse;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.LoggingCacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

/**
 * Step 7: cache-aside for {@code GET /api/orders/{id}}, in Redis.
 *
 * <pre>
 *  GET  ─▶ Redis "order-service:orders::42"?  ── hit ──▶ answer (no SQL)
 *                     │ miss
 *                     ▼
 *          Postgres ─▶ OrderResponse ─▶ put in Redis (TTL 10 min) ─▶ answer
 *
 *  any status change (OrderService, @CacheEvict) ─▶ delete the key, AFTER the transaction commits
 * </pre>
 *
 * Choices, and why:
 * <ul>
 *   <li><b>Cache the response DTO, not the JPA entity.</b> A cached entity is detached: code that loads it and
 *       changes it (as the saga does) would silently lose its changes.</li>
 *   <li><b>JSON, typed to {@link OrderResponse}</b>: readable in redis-cli, and no Java serialization (whose
 *       format breaks when a class changes, and which is a known attack vector).</li>
 *   <li><b>TTL</b>: the safety net. If an eviction is ever missed (a bug, a write that bypasses the service, a
 *       race), the stale entry still disappears after 10 minutes.</li>
 *   <li><b>transactionAware()</b>: evictions run after COMMIT. Evicting before the commit lets a concurrent
 *       reader put the old row back into the cache, where it stays until the TTL.</li>
 *   <li><b>Key prefix with the service name</b>: one Redis may be shared (here: with notification-service).</li>
 *   <li><b>The cache is optional</b>: if Redis fails, log it and read the database (error handler below), with
 *       short Redis timeouts (CODE-002) so a dead Redis doesn't make every request hang.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableCaching
public class OrderCacheConfiguration implements CachingConfigurer {

    public static final String ORDERS = "orders";
    public static final String KEY_PREFIX = "order-service:";
    public static final Duration ORDERS_TTL = Duration.ofMinutes(10);
    static final Duration REDIS_COMMAND_TIMEOUT = Duration.ofMillis(500);
    static final Duration REDIS_CONNECT_TIMEOUT = Duration.ofMillis(500);

    @Bean
    RedisCacheManagerBuilderCustomizer orderCache(JsonMapper jsonMapper) {
        RedisCacheConfiguration orders = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(ORDERS_TTL)
                .prefixCacheNameWith(KEY_PREFIX)                       // key: order-service:orders::42
                .disableCachingNullValues()
                .serializeValuesWith(SerializationPair.fromSerializer(
                        new JacksonJsonRedisSerializer<>(jsonMapper, OrderResponse.class)));
        return builder -> builder
                .withCacheConfiguration(ORDERS, orders)
                .transactionAware()
                .enableStatistics();                                    // hits/misses in /actuator/metrics
    }

    /** Redis errors on get/put/evict are logged and the call goes on as a cache miss. */
    @Override
    public CacheErrorHandler errorHandler() {
        return new LoggingCacheErrorHandler(false);
    }

    /** Lettuce waits 60 s per command by default; a cache that slow is worse than no cache. */
    @Bean
    LettuceClientConfigurationBuilderCustomizer redisCommandTimeout() {
        return builder -> builder.commandTimeout(REDIS_COMMAND_TIMEOUT);
    }

    @Bean
    LettuceClientOptionsBuilderCustomizer redisConnectTimeout() {
        return options -> options
                .socketOptions(SocketOptions.builder().connectTimeout(REDIS_CONNECT_TIMEOUT).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS); // fail fast, don't queue
    }
}
