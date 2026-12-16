package com.example.systemintegration.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Dev/test infrastructure for notification-service: RabbitMQ, Redis (Step 7), Mailpit (fake SMTP + web UI), all in Docker,
 * and the fake SMS gateway (WireMock, in this JVM).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TestcontainersConfiguration.class);

    @Bean
    @ServiceConnection
    RabbitMQContainer rabbitContainer() {
        return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"));
    }

    /** Step 7: the idempotency store. */
    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);
    }

    /** No @ServiceConnection: Boot has none for "some SMTP server", and we use our own properties anyway. */
    @Bean
    Mailpit mailpit() {
        return new Mailpit();
    }

    @Bean
    FakeSmsGateway fakeSmsGateway() {
        return FakeSmsGateway.start(0);
    }

    @Bean
    DynamicPropertyRegistrar outsideWorld(Mailpit mailpit, FakeSmsGateway smsGateway) {
        return registry -> {
            registry.add("notification.smtp-host", mailpit::getHost);
            registry.add("notification.smtp-port", mailpit::smtpPort);
            registry.add("notification.sms-gateway-url", smsGateway::baseUrl);
        };
    }

    @Bean
    ApplicationRunner printDevUrls(RabbitMQContainer rabbit, Mailpit mailpit, FakeSmsGateway smsGateway) {
        return args -> log.info("""

                ===== Dev infrastructure =====
                RabbitMQ UI : {}  (login: guest / ******, default dev account)
                Mailpit UI  : {}  (every email the service sends ends up here)
                SMS gateway : {}  (fake; WireMock admin API under /__admin)
                ==============================""", rabbit.getHttpUrl(), mailpit.webUrl(), smsGateway.baseUrl());
    }
}
