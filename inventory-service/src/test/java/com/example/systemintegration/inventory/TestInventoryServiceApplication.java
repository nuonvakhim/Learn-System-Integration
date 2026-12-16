package com.example.systemintegration.inventory;

import org.springframework.boot.SpringApplication;

/**
 * Runs inventory-service ALONE with its own containers: {@code ./gradlew :inventory-service:bootTestRun}.
 * To run the whole system, use {@code ./gradlew :system-tests:runLocalSystem}.
 */
public class TestInventoryServiceApplication {

    public static void main(String[] args) {
        SpringApplication.from(InventoryServiceApplication::main).with(TestcontainersConfiguration.class).run(args);
    }
}
