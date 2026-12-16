package com.example.systemintegration.notification;

import org.springframework.boot.SpringApplication;

/**
 * Runs notification-service ALONE with its own containers: {@code ./gradlew :notification-service:bootTestRun}.
 * Publish an order event to the {@code orders.events} exchange in the RabbitMQ UI and watch the email arrive in
 * Mailpit. To run the whole system, use {@code ./gradlew :system-tests:runLocalSystem}.
 */
public class TestNotificationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.from(NotificationServiceApplication::main).with(TestcontainersConfiguration.class).run(args);
    }
}
