package com.example.systemintegration.inventory;

import com.example.systemintegration.inventory.messaging.OrderEventsListener;
import com.example.systemintegration.inventory.messaging.RabbitConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecoverer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;

import static com.example.systemintegration.inventory.InventorySagaIntegrationTest.ORDER_IDS;
import static com.example.systemintegration.inventory.InventorySagaIntegrationTest.orderCreatedJson;
import static com.example.systemintegration.inventory.RabbitTestSupport.publishJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step 2 (moved here in Step 4 with the listener): retry with backoff, dead-lettering with the reason,
 * and replay to the original queue.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class InventoryErrorHandlingIntegrationTest {

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    OrderEventsListener listener;

    @Autowired
    StockReservationRepository reservations;

    @Autowired
    MockMvcTester mvc;

    /** Tests share one broker: start each with an empty DLQ so counts are exact. */
    @BeforeEach
    void emptyDeadLetterQueue() {
        admin.purgeQueue(RabbitConfig.DEAD_LETTER_QUEUE, false);
    }

    @Test
    void flakyOrderIsReservedAfterRetries() {
        long orderId = ORDER_IDS.incrementAndGet();

        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY,
                orderCreatedJson(orderId, "flaky", 1));

        // attempt 1 fails, wait 1s, attempt 2 fails, wait 2s, attempt 3 succeeds
        await().atMost(Duration.ofSeconds(15)).until(() -> reservations.existsById(orderId));
        assertThat(listener.attemptsFor(orderId)).isEqualTo(3);
        assertThat(dlqMessageCount()).isZero();
    }

    @Test
    void poisonGoesToTheDlqOnce_withReasonAndOriginalQueue() {
        long orderId = ORDER_IDS.incrementAndGet();

        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY,
                orderCreatedJson(orderId, "poison", 1));

        Message dead = await().atMost(Duration.ofSeconds(10))
                .until(() -> rabbit.receive(RabbitConfig.DEAD_LETTER_QUEUE), Objects::nonNull);
        MessageProperties props = dead.getMessageProperties();
        assertThat(String.valueOf(props.<Object>getHeader(RepublishMessageRecoverer.X_EXCEPTION_MESSAGE)))
                .contains("poison");
        assertThat(String.valueOf(props.<Object>getHeader(RabbitConfig.X_ORIGINAL_QUEUE)))
                .isEqualTo(RabbitConfig.ORDER_CREATED_QUEUE);
        assertThat(listener.attemptsFor(orderId)).as("excluded exception must not be retried").isEqualTo(1);
        assertThat(reservations.existsById(orderId)).isFalse();
    }

    @Test
    void replayRecoversADeadLetteredMessage_toTheOriginalQueue() {
        // A message that died earlier (e.g. while the database was down) and is processable now.
        long orderId = ORDER_IDS.incrementAndGet();
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setHeader(RabbitConfig.X_ORIGINAL_QUEUE, RabbitConfig.ORDER_CREATED_QUEUE);
        rabbit.send(RabbitConfig.DEAD_LETTER_EXCHANGE, RabbitConfig.DEAD_LETTER_QUEUE,
                new Message(orderCreatedJson(orderId, "Mouse", 1).getBytes(StandardCharsets.UTF_8), props));
        await().atMost(Duration.ofSeconds(5)).until(() -> dlqMessageCount() == 1);

        assertThat(mvc.post().uri("/api/admin/dlq/replay?max=10"))
                .hasStatusOk()
                .bodyJson().isLenientlyEqualTo("{\"replayed\":1}");

        await().atMost(Duration.ofSeconds(10)).until(() -> reservations.existsById(orderId));
        assertThat(dlqMessageCount()).isZero();
    }

    @Test
    void replayIsBoundedWhenTheMessageFailsAgain() {
        long orderId = ORDER_IDS.incrementAndGet();
        publishJson(rabbit, RabbitConfig.ORDERS_EXCHANGE, RabbitConfig.ORDER_CREATED_KEY,
                orderCreatedJson(orderId, "poison", 1));
        await().atMost(Duration.ofSeconds(10)).until(() -> dlqMessageCount() == 1);

        // Poison fails again and returns to the DLQ, but this call replays it only once (limit taken at start).
        assertThat(mvc.post().uri("/api/admin/dlq/replay?max=10"))
                .hasStatusOk()
                .bodyJson().isLenientlyEqualTo("{\"replayed\":1}");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(listener.attemptsFor(orderId)).isEqualTo(2);
            assertThat(dlqMessageCount()).isEqualTo(1);
        });
    }

    private long dlqMessageCount() {
        Properties dlq = admin.getQueueProperties(RabbitConfig.DEAD_LETTER_QUEUE);
        assertThat(dlq).isNotNull();
        return ((Number) dlq.get(RabbitAdmin.QUEUE_MESSAGE_COUNT)).longValue();
    }
}
