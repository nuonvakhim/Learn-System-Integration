package com.example.systemintegration.order;

import com.example.systemintegration.TestcontainersConfiguration;
import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.order.messaging.RabbitConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end through real Postgres + RabbitMQ (Testcontainers):
 * service saves order -> publishes event -> listener consumes -> order becomes CONFIRMED.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderFlowIntegrationTest {

    @Autowired
    OrderService orderService;

    @Autowired
    AmqpAdmin rabbitAdmin;

    @Test
    void orderIsConfirmedAsynchronouslyViaRabbitMq() {
        Order order = orderService.create(
                new CreateOrderRequest("Dara", "Keyboard", 2, new BigDecimal("25.50")));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(order.getTotalPrice()).isEqualByComparingTo("51.00");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.CONFIRMED));
    }

    @Test
    void poisonMessageGoesToDeadLetterQueue() {
        Order order = orderService.create(
                new CreateOrderRequest("Dara", "poison", 1, new BigDecimal("1.00")));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            Properties dlq = rabbitAdmin.getQueueProperties(RabbitConfig.CONFIRMATION_DLQ);
            assertThat(dlq).isNotNull();
            assertThat(((Number) dlq.get(RabbitAdmin.QUEUE_MESSAGE_COUNT)).longValue()).isGreaterThanOrEqualTo(1L);
        });
        assertThat(orderService.get(order.getId()).getStatus()).isEqualTo(OrderStatus.CREATED);
    }
}
