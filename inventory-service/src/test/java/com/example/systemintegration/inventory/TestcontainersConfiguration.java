package com.example.systemintegration.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Inventory's own dev/test infrastructure: its own Postgres (database per service) and a RabbitMQ.
 * {@code @ServiceConnection} wires their random ports and credentials into Spring.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TestcontainersConfiguration.class);

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:17"));
    }

    @Bean
    @ServiceConnection
    RabbitMQContainer rabbitContainer() {
        return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"));
    }

    /** Flyway owns the schema; Hibernate only validates the entities against it. */
    @Bean
    HibernatePropertiesCustomizer validateSchemaAgainstMigrations() {
        return props -> props.put("hibernate.hbm2ddl.auto", "validate");
    }

    @Bean
    ApplicationRunner printDevUrls(RabbitMQContainer rabbit) {
        return args -> log.info("""

                ===== Dev infrastructure (inventory-service) =====
                RabbitMQ UI : {}  (login: guest / ******, default dev account)
                ==================================================""", rabbit.getHttpUrl());
    }
}
