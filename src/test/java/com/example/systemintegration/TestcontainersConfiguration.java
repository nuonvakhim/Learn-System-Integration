package com.example.systemintegration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Dev/test infrastructure: Testcontainers starts Postgres, RabbitMQ and Redis in Docker and
 * {@code @ServiceConnection} wires their (random) URLs and credentials into Spring automatically,
 * so no connection settings are needed in application.yaml.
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

    /** Dev-only: let Hibernate create/update tables. Replace with Flyway migrations later (see guide). */
    @Bean
    HibernatePropertiesCustomizer devSchemaGeneration() {
        return props -> props.put("hibernate.hbm2ddl.auto", "update");
    }

    /** Print where to look at RabbitMQ while learning (ports are random each run). */
    @Bean
    ApplicationRunner printDevUrls(RabbitMQContainer rabbit) {
        return args -> log.info("""

                ===== Dev infrastructure =====
                RabbitMQ UI : {}  (login: guest / ******, default dev account)
                ==============================""", rabbit.getHttpUrl());
    }
}
