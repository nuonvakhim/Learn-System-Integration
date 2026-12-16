package com.example.systemintegration.observability;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Step 9: the same observability settings for every service, without an application.yaml in each one.
 * <p>
 * An {@link EnvironmentPostProcessor} runs before the application context exists, for every {@code SpringApplication},
 * {@code @SpringBootTest} included. It adds these values as the <b>lowest-priority</b> property source and only for keys
 * that nothing else set, so a service, a test, an environment variable or {@code --arg} can still override any of them.
 * Registered in {@code META-INF/spring.factories} (Boot finds EnvironmentPostProcessors there, not in AutoConfiguration.imports).
 */
public class ObservabilityDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "observabilityDefaults";

    static final Map<String, Object> DEFAULTS;

    static {
        Map<String, Object> d = new LinkedHashMap<>();
        // Tracing. Boot keeps 10% of traces by default (fine for production volume); for learning, keep them all.
        d.put("management.tracing.sampling.probability", "1.0");
        // RabbitMQ: off by default in Spring AMQP. "template" = a span per send + the traceparent header on the message;
        // "listener" = continue the trace from that header when consuming (and put traceId/spanId in the log lines).
        d.put("spring.rabbitmq.template.observation-enabled", "true");
        d.put("spring.rabbitmq.listener.simple.observation-enabled", "true");
        // The outbox relay is a @Scheduled task that runs every 500 ms: one new trace per tick, mostly empty. Noise.
        d.put("management.observations.enable.tasks.scheduled.execution", "false");
        // Metrics: every meter gets application=<service>, so one Prometheus can tell the services apart.
        d.put("management.metrics.tags.application", "${spring.application.name:unknown}");
        // Latency histograms for HTTP requests: lets Prometheus compute p95/p99 across instances.
        d.put("management.metrics.distribution.percentiles-histogram.http.server.requests", "true");
        // Actuator: what to expose over HTTP. (In production: a separate management port, behind authentication.)
        d.put("management.endpoints.web.exposure.include", "health,info,metrics,prometheus");
        // Health: /actuator/health/liveness and /readiness for Kubernetes-style probes; details for learning.
        d.put("management.endpoint.health.probes.enabled", "true");
        d.put("management.endpoint.health.show-details", "always");
        DEFAULTS = Map.copyOf(d);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> missing = new LinkedHashMap<>();
        DEFAULTS.forEach((key, value) -> {
            if (!environment.containsProperty(key)) {
                missing.put(key, value);
            }
        });
        environment.getPropertySources().addLast(new MapPropertySource(SOURCE_NAME, missing));
    }

    /** Last: after application.yaml has been loaded, so {@code containsProperty} sees what the service set itself. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
