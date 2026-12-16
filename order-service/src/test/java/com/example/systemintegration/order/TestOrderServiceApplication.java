package com.example.systemintegration.order;

import org.springframework.boot.SpringApplication;

/**
 * Runs order-service ALONE with its own containers: {@code ./gradlew :order-service:bootTestRun}.
 * Nobody answers its OrderCreated events, so orders stay CREATED. To run the whole system, use
 * {@code ./gradlew :system-tests:runLocalSystem}.
 */
public class TestOrderServiceApplication {

    public static void main(String[] args) {
        SpringApplication.from(OrderServiceApplication::main).with(TestcontainersConfiguration.class).run(args);
    }
}
