package com.example.systemintegration.outbox;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Step 9: carries a trace across the outbox's "gap". The business transaction commits now, the relay sends later on
 * another thread: nothing connects the two unless we write the trace context down with the event.
 * <pre>
 *   POST /api/orders (trace T)                              OutboxRelay, 300 ms later (no trace)
 *     Outbox.append ── capture(): {"traceparent":"00-T-…"} ──▶ outbox_event.trace_headers
 *                                                                   │ startPublishSpan(): a span in trace T
 *                                                                   ▼
 *                                                RabbitTemplate.send ── traceparent: 00-T-… ──▶ consumer, still trace T
 * </pre>
 * The same thing a {@code RabbitTemplate} does with a message header, done by hand with a database column: inject
 * the context into a map ({@link Propagator#inject}), extract it later ({@link Propagator#extract}).
 * Without tracing on the classpath (no Tracer bean) it does nothing.
 */
class OutboxTracing {

    private static final TypeReference<Map<String, String>> HEADERS = new TypeReference<>() {
    };

    private final ObjectProvider<Tracer> tracer;
    private final ObjectProvider<Propagator> propagator;
    private final JsonMapper jsonMapper;

    OutboxTracing(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator, JsonMapper jsonMapper) {
        this.tracer = tracer;
        this.propagator = propagator;
        this.jsonMapper = jsonMapper;
    }

    /** The current trace context as JSON headers ({@code {"traceparent": "00-<traceId>-<spanId>-01"}}), or null. */
    @Nullable String captureCurrent() {
        Tracer t = tracer.getIfAvailable();
        Propagator p = propagator.getIfAvailable();
        Span current = t == null ? null : t.currentSpan();
        if (p == null || current == null) {
            return null;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        p.inject(current.context(), headers, Map::put);
        return headers.isEmpty() ? null : jsonMapper.writeValueAsString(headers);
    }

    /**
     * A span for publishing this event, as a CHILD of the trace that recorded it (or a new trace if none was stored).
     * The RabbitTemplate's own "send" span then nests inside it and writes its traceparent on the message.
     */
    @Nullable Span startPublishSpan(OutboxEvent event, long delayMillis) {
        Tracer t = tracer.getIfAvailable();
        Propagator p = propagator.getIfAvailable();
        if (t == null || p == null) {
            return null;
        }
        Map<String, String> headers = event.getTraceHeaders() == null
                ? Map.of() : jsonMapper.readValue(event.getTraceHeaders(), HEADERS);
        return p.extract(headers, Map::get)
                .name("outbox publish " + event.getRoutingKey())
                .tag("outbox.event.id", event.getId().toString())
                .tag("outbox.delay.ms", String.valueOf(delayMillis)) // how long it waited in the table
                .start();
    }

    Tracer.@Nullable SpanInScope inScope(@Nullable Span span) {
        Tracer t = tracer.getIfAvailable();
        return span == null || t == null ? null : t.withSpan(span);
    }
}
