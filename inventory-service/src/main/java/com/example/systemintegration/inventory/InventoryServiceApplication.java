package com.example.systemintegration.inventory;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;

import java.util.Map;

/**
 * Inventory service (Step 4): a separate deployable with its own database. It talks to order-service only
 * through RabbitMQ.
 */
@SpringBootApplication
public class InventoryServiceApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(InventoryServiceApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "inventory-service",
                "server.port", "8081",
                // Step 10: Swagger UI must not send our API document's URL to the public validator.swagger.io
                "springdoc.swagger-ui.validator-url", "none"));
        app.run(args);
    }

    @Bean
    FlywayConfigurationCustomizer inventoryMigrations() {
        return flyway -> flyway.locations("classpath:db/migration/inventory");
    }
}
