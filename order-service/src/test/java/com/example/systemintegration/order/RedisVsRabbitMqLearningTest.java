package com.example.systemintegration.order;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 7, a learning test (it tests Redis and RabbitMQ, not our code): three ways to "send a message", and what
 * happens when the receiver isn't there at that moment.
 *
 * <table>
 *   <tr><th></th><th>Redis pub/sub</th><th>Redis Streams</th><th>RabbitMQ queue</th></tr>
 *   <tr><td>receiver offline</td><td>message LOST</td><td>kept in the stream</td><td>kept in the queue</td></tr>
 *   <tr><td>acknowledgement</td><td>none</td><td>XACK per consumer group</td><td>ack per message</td></tr>
 * </table>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RedisVsRabbitMqLearningTest {

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    RedisConnectionFactory redisConnectionFactory;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin amqpAdmin;

    @Test
    void redisPubSub_isFireAndForget_onlySubscribersConnectedRightNowGetTheMessage() throws Exception {
        String channel = "learning.pubsub." + UUID.randomUUID();

        // PUBLISH returns how many clients received it. Nobody is subscribed yet: 0, and the message is gone.
        Long receivers = redis.convertAndSend(channel, "sent while nobody was listening");
        assertThat(receivers).isZero();

        List<String> received = new CopyOnWriteArrayList<>();
        RedisMessageListenerContainer subscriber = new RedisMessageListenerContainer();
        subscriber.setConnectionFactory(redisConnectionFactory);
        subscriber.addMessageListener((message, pattern) ->
                received.add(new String(message.getBody(), StandardCharsets.UTF_8)), new ChannelTopic(channel));
        subscriber.afterPropertiesSet();
        subscriber.start();
        try {
            // Subscribing is asynchronous: wait until Redis counts our subscriber.
            await().atMost(Duration.ofSeconds(5)).until(() -> redis.convertAndSend(channel, "ping") > 0);

            redis.convertAndSend(channel, "sent while listening");

            await().atMost(Duration.ofSeconds(5)).until(() -> received.contains("sent while listening"));
            assertThat(received).doesNotContain("sent while nobody was listening"); // never coming back
        } finally {
            subscriber.destroy();
        }
    }

    @Test
    void rabbitMq_keepsTheMessageInTheQueueUntilAConsumerTakesIt() {
        String queue = amqpAdmin.declareQueue(new Queue("learning.queue." + UUID.randomUUID(), false, true, false));

        rabbit.convertAndSend("", queue, "sent while nobody was listening"); // default exchange: routing key = queue

        // Some time later, a consumer shows up:
        assertThat(rabbit.receiveAndConvert(queue, 2_000)).isEqualTo("sent while nobody was listening");
    }

    @Test
    void redisStreams_keepMessagesToo_andAConsumerGroupTracksWhatWasReadAndAcknowledged() {
        String stream = "learning.stream." + UUID.randomUUID();
        try {
            redis.opsForStream().add(StreamRecords.string(Map.of("orderId", "42")).withStreamKey(stream)); // XADD
            redis.opsForStream().createGroup(stream, ReadOffset.from("0"), "notifier");                    // later

            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(      // XREADGROUP
                    Consumer.from("notifier", "instance-1"),
                    StreamReadOptions.empty().count(10),
                    StreamOffset.create(stream, ReadOffset.lastConsumed()));

            assertThat(records).hasSize(1);
            assertThat(records.getFirst().getValue()).containsEntry("orderId", "42");
            // Read but not yet acknowledged = "pending": if instance-1 dies now, another consumer can claim it.
            assertThat(redis.opsForStream().pending(stream, "notifier").getTotalPendingMessages()).isEqualTo(1);

            redis.opsForStream().acknowledge(stream, "notifier", records.getFirst().getId());           // XACK

            assertThat(redis.opsForStream().pending(stream, "notifier").getTotalPendingMessages()).isZero();
        } finally {
            redis.delete(stream);
        }
    }
}
