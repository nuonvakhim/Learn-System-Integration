package com.example.systemintegration.notification.flow;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Step 7: Redis is a remote call too (CODE-002). Lettuce waits up to 60 s per command by default. If Redis
 * is down, the idempotency check fails within a second, and the message goes to the DLQ instead of hanging.
 */
@Configuration(proxyBeanMethods = false)
class RedisTimeouts {

    @Bean
    LettuceClientConfigurationBuilderCustomizer redisCommandTimeout() {
        return builder -> builder.commandTimeout(Duration.ofMillis(500));
    }

    @Bean
    LettuceClientOptionsBuilderCustomizer redisConnectTimeout() {
        return options -> options
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(500)).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }
}
