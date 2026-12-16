package com.example.systemintegration.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Where the outside systems are and how long we wait for them. The defaults match a local Mailpit (SMTP on 1025)
 * and the fake SMS gateway that {@code ./gradlew :system-tests:runLocalSystem} starts.
 *
 * <p>Our own properties instead of Boot's {@code spring.mail.*}: Boot creates its mail sender only if
 * {@code spring.mail.host} is set when the application starts. Tests learn Mailpit's random port later
 * (DynamicPropertyRegistrar), and the same problem bit Step 5's {@code @FeignClient} URL.
 *
 * <p>Worst case per notification (CODE-002, every outside call is bounded): 3 attempts × (1 s connect + 2 s read)
 * plus ~0.6 s of backoff, about 10 s. Then the message goes to the DLQ; nothing waits forever.
 */
@ConfigurationProperties("notification")
public record NotificationProperties(
        @DefaultValue("localhost") String smtpHost,
        @DefaultValue("1025") int smtpPort,
        @DefaultValue("orders@shop.example") String mailFrom,
        @DefaultValue("http://localhost:8090") String smsGatewayUrl,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("2s") Duration readTimeout,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("200ms") Duration retryBackoff,
        // Step 7: idempotency records in Redis. A message is IN_PROGRESS at most this long (then a copy may run)...
        @DefaultValue("5m") Duration inProgressTtl,
        // ...and remembered as DONE this long: longer than any duplicate can arrive late (outbox redelivery, replays).
        @DefaultValue("7d") Duration processedTtl
) {
}
