package com.example.systemintegration.order.batch;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Step 8: "import the partner's orders every night". The cron comes from {@link OrderImportProperties#cron()}
 * (default 02:00 every day, server time zone); "-" turns it off.
 * <p>
 * In production you run this on ONE instance only (or with a lock such as ShedLock): two instances could pick up
 * the same file at the same moment. Spring Batch would refuse the second run of the same file
 * (JobExecutionAlreadyRunningException), but only once the first one has registered its execution.
 */
@Slf4j
@Configuration
@EnableScheduling
@RequiredArgsConstructor
class NightlyOrderImport implements SchedulingConfigurer {

    private final OrderImports orderImports;
    private final OrderImportProperties properties;

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if ("-".equals(properties.cron())) {
            log.info("Nightly order import is off (order.import.cron=-)");
            return;
        }
        registrar.addCronTask(this::run, properties.cron());
        log.info("Nightly order import scheduled at '{}', inbox {}", properties.cron(), properties.inbox().toAbsolutePath());
    }

    private void run() {
        try {
            orderImports.importInbox();
        } catch (RuntimeException e) {
            log.error("Nightly order import failed", e); // don't kill the scheduler thread; tomorrow is another run
        }
    }
}
