package com.example.systemintegration.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Step 9: the outbox's health in numbers. The three questions you ask about any queue:
 * <ul>
 *   <li>{@code outbox.events.pending} (gauge): how many wait right now? Read from the table at each scrape.</li>
 *   <li>{@code outbox.events.delay} (timer): how long did they wait between commit and publish? Its max and p99
 *       are the outbox's lag, the thing to alert on ("events older than 1 minute").</li>
 *   <li>{@code outbox.events.published} (counter): how many go through? The rate shows throughput, and a rate of 0
 *       while pending grows means the relay is stuck (broker down, relay thread dead).</li>
 * </ul>
 * Each service has its own outbox; the {@code application} tag (ObservabilityDefaults) tells them apart.
 * No {@code baseUnit("events")}: Prometheus appends the unit to the name ({@code outbox_events_pending_events}).
 */
class OutboxMetrics implements MeterBinder {

    private final OutboxRepository repository;
    private Counter published;
    private Timer delay;

    OutboxMetrics(OutboxRepository repository) {
        this.repository = repository;
        bindTo(new SimpleMeterRegistry()); // usable before (or without) a real registry
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("outbox.events.pending", repository, OutboxRepository::countByPublishedAtIsNull)
                .description("Events recorded but not yet published")
                .register(registry);
        published = Counter.builder("outbox.events.published")
                .description("Events published to the broker")
                .register(registry);
        delay = Timer.builder("outbox.events.delay")
                .description("Time between recording an event and publishing it")
                .publishPercentileHistogram()
                .register(registry);
    }

    void published(List<OutboxEvent> batch, Instant publishedAt) {
        published.increment(batch.size());
        batch.forEach(event -> delay.record(Duration.between(event.getCreatedAt(), publishedAt)));
    }
}
