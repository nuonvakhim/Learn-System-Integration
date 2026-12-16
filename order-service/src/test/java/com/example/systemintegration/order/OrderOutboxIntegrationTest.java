package com.example.systemintegration.order;

import com.example.systemintegration.order.api.CreateOrderRequest;
import com.example.systemintegration.outbox.OutboxEvent;
import com.example.systemintegration.outbox.OutboxRepository;
import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Step 3: Transactional Outbox in order-service, against real Postgres + RabbitMQ.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderOutboxIntegrationTest {

    @Autowired
    OrderService orderService;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    OutboxRepository outboxRepository;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    RabbitMQContainer rabbit;

    @Test
    void orderAndEventAreSavedAtomically_rollbackRemovesBoth() {
        long ordersBefore = orderRepository.count();
        long eventsBefore = outboxRepository.count();

        // Something fails AFTER the order and its event were written, but before commit.
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            orderService.create(new CreateOrderRequest("Dara", "Keyboard", 1, new BigDecimal("10.00")));
            throw new IllegalStateException("simulated failure after saving");
        })).isInstanceOf(IllegalStateException.class);

        // Before Step 3 the event would already be in RabbitMQ for an order that doesn't exist.
        assertThat(orderRepository.count()).isEqualTo(ordersBefore);
        assertThat(outboxRepository.count()).isEqualTo(eventsBefore);
    }

    @Test
    void relayPublishesTheEventAndMarksItPublished() {
        Order order = orderService.create(new CreateOrderRequest("Dara", "Mouse", 1, new BigDecimal("15.00")));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<OutboxEvent> events = eventsOf(order);
            assertThat(events).hasSize(1);
            assertThat(events.getFirst().getPublishedAt()).isNotNull();
            assertThat(events.getFirst().getRoutingKey()).isEqualTo("order.created");
        });
    }

    @Test
    void ordersAreAcceptedWhileTheBrokerIsDown_andPublishedWhenItReturns() {
        DockerClient docker = rabbit.getDockerClient();
        docker.pauseContainerCmd(rabbit.getContainerId()).exec(); // broker frozen, same ports when unpaused
        Order order;
        try {
            // Before Step 3 this call published to RabbitMQ directly, so it depended on the broker being up.
            order = orderService.create(new CreateOrderRequest("Dara", "Desk", 1, new BigDecimal("200.00")));
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED);

            // While the broker is down, the event waits safely in the outbox.
            await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertThat(eventsOf(order).getFirst().getPublishedAt()).isNull());
        } finally {
            docker.unpauseContainerCmd(rabbit.getContainerId()).exec();
        }

        // Broker is back: the relay catches up without anyone doing anything.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(eventsOf(order).getFirst().getPublishedAt()).isNotNull());
    }

    private List<OutboxEvent> eventsOf(Order order) {
        return outboxRepository.findByAggregateTypeAndAggregateId("Order", String.valueOf(order.getId()));
    }
}
