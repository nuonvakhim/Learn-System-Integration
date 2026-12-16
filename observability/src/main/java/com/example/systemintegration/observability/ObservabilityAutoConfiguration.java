package com.example.systemintegration.observability;

import io.micrometer.tracing.Tracer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * Step 9: the beans of the observability module. The property defaults are in {@link ObservabilityDefaults}.
 */
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration")
@ConditionalOnClass(Tracer.class)
public class ObservabilityAutoConfiguration {

    /**
     * Boot's {@code ServerHttpObservationFilter} (which starts the request span) has order HIGHEST_PRECEDENCE + 1.
     * This one comes right after it, so the span is already there.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnBean(Tracer.class)
    FilterRegistrationBean<TraceIdResponseHeaderFilter> traceIdResponseHeaderFilter(Tracer tracer) {
        FilterRegistrationBean<TraceIdResponseHeaderFilter> registration =
                new FilterRegistrationBean<>(new TraceIdResponseHeaderFilter(tracer));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }
}
