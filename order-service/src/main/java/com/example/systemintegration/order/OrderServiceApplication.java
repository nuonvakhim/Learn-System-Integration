package com.example.systemintegration.order;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;

import java.util.Map;

/**
 * Order service (Step 4). Scans only {@code com.example.systemintegration.order}; the outbox comes in through its
 * auto-configuration (see the outbox module).
 * <p>
 * Step 8: Boot would run every {@code Job} bean once at startup ({@code JobLauncherApplicationRunner}). That suits
 * a one-shot batch application (start, run the job, exit), not a service whose import job needs a file and runs
 * at night. Excluding the runner here also applies to every {@code @SpringBootTest}, which use this class.
 * (The property {@code spring.batch.job.enabled=false} does the same.)
 */
@SpringBootApplication(excludeName = "org.springframework.boot.batch.autoconfigure.BatchJobLauncherAutoConfiguration")
public class OrderServiceApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(OrderServiceApplication.class);
        // Lowest-priority defaults: application.yaml, environment variables or --args override them.
        app.setDefaultProperties(Map.of(
                "spring.application.name", "order-service",
                "server.port", "8080",
                // Step 10: Swagger UI must not send our API document's URL to the public validator.swagger.io
                "springdoc.swagger-ui.validator-url", "none"));
        app.run(args);
    }

    /**
     * Each service keeps its migrations in its own folder. When both services run in one JVM
     * (system-tests), they share a classpath, and the default {@code db/migration} would mix them.
     */
    @Bean
    FlywayConfigurationCustomizer orderMigrations() {
        return flyway -> flyway.locations("classpath:db/migration/order");
    }
}
