package com.example.systemintegration.notification;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.util.Map;

/**
 * Notification service (Step 6). It listens to order events and tells the customer by email or SMS.
 * The whole flow is one Spring Integration pipeline: see {@link com.example.systemintegration.notification.flow.NotificationFlows}.
 *
 * <p>It has no database: it owns no business data, it only translates events into messages for the outside world.
 */
@SpringBootApplication
@EnableConfigurationProperties(NotificationProperties.class)
public class NotificationServiceApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(NotificationServiceApplication.class);
        app.setDefaultProperties(Map.of(
                "spring.application.name", "notification-service",
                "server.port", "8082",
                // /actuator/integrationgraph: the flow as JSON (nodes = channels and endpoints, links = arrows)
                "management.endpoints.web.exposure.include", "health,info,metrics,prometheus,integrationgraph")); // Step 9: + metrics
        app.run(args);
    }
}
