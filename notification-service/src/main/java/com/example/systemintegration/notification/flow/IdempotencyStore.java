package com.example.systemintegration.notification.flow;

import com.example.systemintegration.notification.NotificationProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Step 7: the Idempotent Receiver's memory, in Redis. Shared by all instances of the service, kept across restarts,
 * and cleaned up by itself (TTL). One key per message: {@code notification-service:processed:<message id>}.
 *
 * <pre>
 *  claim     SET key IN_PROGRESS NX EX 5m   → true: process it.  false: someone has (or had) it → duplicate
 *  complete  SET key DONE EX 7d             (after the email/SMS was sent, or the event was filtered out)
 *  release   DEL key                        (it failed and went to the DLQ: a replay must not be a "duplicate")
 * </pre>
 *
 * Why two states (Step 6 only had "seen"): "seen on arrival" turns a crash in the middle into a LOST notification,
 * because the redelivery looks like a duplicate. Here, an IN_PROGRESS key only blocks new copies; a message
 * that RabbitMQ <i>redelivers</i> (its consumer died before acknowledging) may take over. And if nobody comes
 * back, IN_PROGRESS expires after 5 minutes.
 *
 * <p>Why not Spring Integration's {@code RedisMetadataStore}: it keeps every key in ONE Redis hash, with no
 * expiry per entry, so it grows forever.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IdempotencyStore {

    public static final String KEY_PREFIX = "notification-service:processed:";
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String DONE = "DONE";

    private final StringRedisTemplate redis;
    private final NotificationProperties properties;

    /**
     * @param redelivered RabbitMQ's redelivered flag: this exact delivery was given to a consumer before, which
     *                    didn't acknowledge it (crashed, lost its connection).
     * @return true if the caller should process the message
     */
    public boolean claim(String messageId, boolean redelivered) {
        String key = KEY_PREFIX + messageId;
        if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, IN_PROGRESS, properties.inProgressTtl()))) {
            return true;
        }
        if (redelivered && IN_PROGRESS.equals(redis.opsForValue().get(key))) {
            log.warn("Message {} was in progress when its consumer went away; taking it over", messageId);
            redis.expire(key, properties.inProgressTtl());
            return true;
        }
        return false;
    }

    public void complete(String messageId) {
        redis.opsForValue().set(KEY_PREFIX + messageId, DONE, properties.processedTtl());
    }

    public void release(String messageId) {
        redis.delete(KEY_PREFIX + messageId);
    }
}
