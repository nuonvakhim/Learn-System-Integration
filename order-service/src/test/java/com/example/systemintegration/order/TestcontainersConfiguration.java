package com.example.systemintegration.order;

import com.example.systemintegration.order.payment.FakePaymentGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Dev/test infrastructure: Testcontainers starts Postgres, RabbitMQ and Redis in Docker and
 * {@code @ServiceConnection} wires their (random) URLs and credentials into Spring automatically,
 * so no connection settings are needed in application.yaml.
 * Step 5 adds a fake payment gateway (WireMock, in this JVM).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TestcontainersConfiguration.class);

    // Images pinned to major versions (":latest" can change under you).
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:17"));
    }

    @Bean
    @ServiceConnection
    RabbitMQContainer rabbitContainer() {
        // "-management" tag includes the web UI for inspecting exchanges/queues/messages
        return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"));
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);
    }

    /** Step 5: the external payment gateway, faked. Stopped when the context closes ({@code close()}). */
    @Bean
    FakePaymentGateway fakePaymentGateway() {
        return FakePaymentGateway.start(0);
    }

    /** Points the Feign client at the fake: there's no service connection for "some HTTP API", so we set the URL. */
    @Bean
    DynamicPropertyRegistrar paymentGatewayUrl(FakePaymentGateway gateway) {
        return registry -> registry.add("payment-gateway.url", gateway::baseUrl);
    }

    /**
     * Step 3: Flyway owns the schema (src/main/resources/db/migration). Hibernate only VALIDATES that the
     * entities match the migrated tables, so a forgotten migration fails at startup, not in production.
     */
    @Bean
    HibernatePropertiesCustomizer validateSchemaAgainstMigrations() {
        return props -> props.put("hibernate.hbm2ddl.auto", "validate");
    }

    /** Print where to look while learning (ports are random each run). */
    @Bean
    ApplicationRunner printDevUrls(RabbitMQContainer rabbit, FakePaymentGateway gateway) {
        return args -> log.info("""

                ===== Dev infrastructure =====
                RabbitMQ UI     : {}  (login: guest / ******, default dev account)
                Payment gateway : {}  (fake; WireMock admin API under /__admin)
                ==============================""", rabbit.getHttpUrl(), gateway.baseUrl());
    }
}
