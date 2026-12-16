package com.example.systemintegration.outbox;

import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Step 4: the outbox is a shared library. A service gets it just by adding {@code implementation project(':outbox')}.
 * That works the same way as Spring Boot's own starters: this class is listed in
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}.
 *
 * <ul>
 *   <li>{@code @AutoConfigurationPackage}: adds this package to the packages Boot scans for JPA entities and
 *       Spring Data repositories, so {@link OutboxEvent} and {@link OutboxRepository} are found even though
 *       they are not under the service's own package. Unlike {@code @EntityScan}, this ADDS to the service's
 *       packages instead of replacing them.</li>
 *   <li>{@code beforeName}: must run before JPA auto-configuration reads that package list.</li>
 * </ul>
 *
 * Each service still owns its {@code outbox_event} table in its own database (its own Flyway migration).
 * Services share code, never tables.
 */
@AutoConfiguration(beforeName = {
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration"})
@AutoConfigurationPackage(basePackageClasses = OutboxEvent.class)
@EnableScheduling
@Import({Outbox.class, OutboxRelay.class, OutboxTracing.class, OutboxMetrics.class}) // Step 9: + tracing, metrics
public class OutboxAutoConfiguration {

    /**
     * Publisher confirms: the broker acknowledges each published message once it has taken responsibility for it.
     * OutboxRelay waits for that ({@code waitForConfirmsOrDie}) before marking events as published, so the outbox
     * turns them on. (The usual way is the property {@code spring.rabbitmq.publisher-confirm-type=simple}.)
     * <p>{@code static}: a BeanPostProcessor must be created before other beans.
     */
    @Bean
    static BeanPostProcessor outboxPublisherConfirms() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof CachingConnectionFactory connectionFactory) {
                    connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE);
                }
                return bean;
            }
        };
    }
}
