package com.example.systemintegration.system;

import com.example.systemintegration.inventory.InventoryServiceApplication;
import com.example.systemintegration.notification.FakeSmsGateway;
import com.example.systemintegration.notification.Mailpit;
import com.example.systemintegration.notification.NotificationServiceApplication;
import com.example.systemintegration.order.OrderServiceApplication;
import com.example.systemintegration.order.payment.FakePaymentGateway;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The whole system on your machine, as it would be deployed, minus the network:
 *
 * <pre>
 *   [payment gateway] (external; faked with WireMock, Step 5)
 *            ▲ HTTP
 *            │
 *   [order-service :8080] ──▶ Postgres "orders"      ─┐     partner CSV files ──▶ build/order-import/inbox
 *     (Step 9: every service sends its spans to Jaeger over OTLP; one trace id crosses all of them)
 *     (Step 8: Spring Batch imports the inbox nightly) │
 *            ▲   │                                    │  each service has its OWN database
 *            │   ▼                                    │
 *          RabbitMQ (shared broker) ───────────────────┼──▶ [notification-service :8082] (Step 6, no database)
 *            ▲   │                                    │        │ SMTP              │ HTTP
 *            │   ▼                                    │        ▼                   ▼
 *   [inventory-service :8081] ──▶ Postgres "inventory" ┘     Mailpit         [SMS gateway] (faked, WireMock)
 * </pre>
 *
 * All Spring Boot apps run in this one JVM (handy for learning and testing), but they share nothing except the
 * broker: separate application contexts, separate databases, and separate scanned packages.
 *
 * <p>Run it: {@code ./gradlew :system-tests:runLocalSystem}. The end-to-end tests also use it, on random ports.
 */
public final class LocalSystem implements AutoCloseable {

    /** Step 8: order-service's CSV import folders. Drop a file in the inbox, then POST /admin/order-imports/run. */
    static final Path ORDER_IMPORT_INBOX = Path.of("build", "order-import", "inbox").toAbsolutePath();
    static final Path ORDER_IMPORT_PROCESSED = Path.of("build", "order-import", "processed").toAbsolutePath();

    private final PostgreSQLContainer orderDb =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17")).withDatabaseName("orders");
    private final PostgreSQLContainer inventoryDb =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17")).withDatabaseName("inventory");
    private final RabbitMQContainer rabbit = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"));
    private final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379); // Step 7: cache + idempotency
    private final Mailpit mailpit = new Mailpit(); // Step 6: fake SMTP server + web UI
    // Step 9: Jaeger (Apache-2.0) collects the services' spans over OTLP (port 4318) and shows them (UI on 16686).
    // In-memory storage: traces are gone when it stops. Fine for local runs.
    private final GenericContainer<?> jaeger =
            new GenericContainer<>(DockerImageName.parse("jaegertracing/jaeger:2.10.0")).withExposedPorts(16686, 4318);

    private FakePaymentGateway paymentGateway; // Step 5: the external payment gateway, faked with WireMock
    private FakeSmsGateway smsGateway;         // Step 6: the external SMS gateway, faked with WireMock
    private ConfigurableApplicationContext orderService;
    private ConfigurableApplicationContext inventoryService;
    private ConfigurableApplicationContext notificationService;

    /** Everything on random free ports (tests). */
    public static LocalSystem start() {
        return start(0, 0, 0, 0, 0);
    }

    public static LocalSystem start(int orderPort, int inventoryPort, int notificationPort,
                                    int paymentGatewayPort, int smsGatewayPort) {
        LocalSystem system = new LocalSystem();
        try {
            system.startAll(orderPort, inventoryPort, notificationPort, paymentGatewayPort, smsGatewayPort);
            return system;
        } catch (RuntimeException startupFailure) {
            // E.g. "Port 8081 was already in use". Without this, the WireMock servers (non-daemon threads) keep
            // the JVM alive after main() has died, still holding their ports and the containers.
            try {
                system.close();
            } catch (RuntimeException closeFailure) {
                startupFailure.addSuppressed(closeFailure);
            }
            throw startupFailure;
        }
    }

    private void startAll(int orderPort, int inventoryPort, int notificationPort,
                          int paymentGatewayPort, int smsGatewayPort) {
        Startables.deepStart(orderDb, inventoryDb, rabbit, redis, mailpit, jaeger).join();
        paymentGateway = FakePaymentGateway.start(paymentGatewayPort);
        smsGateway = FakeSmsGateway.start(smsGatewayPort);

        inventoryService = new SpringApplicationBuilder(InventoryServiceApplication.class)
                .run(args("inventory-service", inventoryPort, inventoryDb,
                        // Don't load order-service's application.yaml, which is on the same classpath here.
                        "--spring.config.name=inventory-service"));

        orderService = new SpringApplicationBuilder(OrderServiceApplication.class)
                .run(args("order-service", orderPort, orderDb,
                        "--spring.data.redis.host=" + redis.getHost(),
                        "--spring.data.redis.port=" + redis.getMappedPort(6379),
                        "--payment-gateway.url=" + paymentGateway.baseUrl(),
                        "--order.import.inbox=" + ORDER_IMPORT_INBOX,
                        "--order.import.processed=" + ORDER_IMPORT_PROCESSED));

        notificationService = new SpringApplicationBuilder(NotificationServiceApplication.class)
                .run(args("notification-service", notificationPort, null,
                        "--spring.config.name=notification-service",
                        // One JVM = one classpath: the other services' jars (JDBC, the outbox library) are visible
                        // here, and their auto-configuration would try to give this service a database. In
                        // production notification-service is its own jar without them; here we switch them off.
                        "--spring.autoconfigure.exclude="
                                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                                + "com.example.systemintegration.outbox.OutboxAutoConfiguration",
                        "--management.endpoints.web.exposure.include=health,info,metrics,prometheus,integrationgraph",
                        // Step 7: the same Redis as order-service; keys are prefixed with the service name
                        "--spring.data.redis.host=" + redis.getHost(),
                        "--spring.data.redis.port=" + redis.getMappedPort(6379),
                        "--notification.smtp-host=" + mailpit.getHost(),
                        "--notification.smtp-port=" + mailpit.smtpPort(),
                        "--notification.sms-gateway-url=" + smsGateway.baseUrl()));
    }

    /** Connection settings come from the containers at runtime: random ports, generated dev credentials. */
    private String[] args(String name, int port, PostgreSQLContainer db, String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.application.name=" + name,
                "--server.port=" + port,
                "--spring.rabbitmq.host=" + rabbit.getHost(),
                "--spring.rabbitmq.port=" + rabbit.getAmqpPort(),
                "--spring.rabbitmq.username=" + rabbit.getAdminUsername(),
                "--spring.rabbitmq.password=" + rabbit.getAdminPassword(),
                // Step 9: send spans to Jaeger. Unset (as in the per-service tests), nothing is exported.
                "--management.opentelemetry.tracing.export.otlp.endpoint=http://" + jaeger.getHost() + ":"
                        + jaeger.getMappedPort(4318) + "/v1/traces",
                // Step 10: as in the services' main(): no call from Swagger UI to the public validator.swagger.io
                "--springdoc.swagger-ui.validator-url=none"));
        if (db != null) {
            args.addAll(List.of(
                    "--spring.datasource.url=" + db.getJdbcUrl(),
                    "--spring.datasource.username=" + db.getUsername(),
                    "--spring.datasource.password=" + db.getPassword(),
                    "--spring.jpa.hibernate.ddl-auto=validate"));
        }
        args.addAll(List.of(extra));
        return args.toArray(String[]::new);
    }

    public String orderServiceUrl() {
        return urlOf(orderService);
    }

    public String inventoryServiceUrl() {
        return urlOf(inventoryService);
    }

    public String notificationServiceUrl() {
        return urlOf(notificationService);
    }

    private static String urlOf(ConfigurableApplicationContext service) {
        return "http://localhost:" + service.getEnvironment().getProperty("local.server.port");
    }

    /** Step 9: Jaeger's UI, and its HTTP API ({@code /api/traces/<traceId>}). */
    public String jaegerUrl() {
        return "http://" + jaeger.getHost() + ":" + jaeger.getMappedPort(16686);
    }

    public String rabbitManagementUrl() {
        return rabbit.getHttpUrl();
    }

    public FakePaymentGateway paymentGateway() {
        return paymentGateway;
    }

    public FakeSmsGateway smsGateway() {
        return smsGateway;
    }

    public Mailpit mailpit() {
        return mailpit;
    }

    @Override
    public void close() {
        for (ConfigurableApplicationContext service : new ConfigurableApplicationContext[]{
                notificationService, orderService, inventoryService}) {
            if (service != null) {
                service.close();
            }
        }
        if (paymentGateway != null) {
            paymentGateway.close();
        }
        if (smsGateway != null) {
            smsGateway.close();
        }
        mailpit.stop();
        jaeger.stop();
        redis.stop();
        rabbit.stop();
        inventoryDb.stop();
        orderDb.stop();
    }

    public static void main(String[] args) throws InterruptedException {
        // Fixed ports, so the curl commands below work. Override one that is taken on your machine, e.g.
        // ./gradlew :system-tests:runLocalSystem -PinventoryPort=8083   (see system-tests/build.gradle)
        int orderPort = Integer.getInteger("localSystem.orderPort", 8080);
        int inventoryPort = Integer.getInteger("localSystem.inventoryPort", 8081);
        int notificationPort = Integer.getInteger("localSystem.notificationPort", 8082);
        LocalSystem system = start(orderPort, inventoryPort, notificationPort,
                Integer.getInteger("localSystem.paymentGatewayPort", 8089),
                Integer.getInteger("localSystem.smsGatewayPort", 8090));
        Runtime.getRuntime().addShutdownHook(new Thread(system::close));
        String banner = """

                ===================== Local system is up =====================
                order-service        : %s/api/orders
                inventory-service    : %s/api/stock
                notification-service : %s/actuator/integrationgraph   (the Step 6 flow as JSON)
                payment gateway      : %s   (fake, WireMock; requests: %<s/__admin/requests)
                SMS gateway          : %s   (fake, WireMock; requests: %<s/__admin/requests)
                Mailpit (emails)     : %s   <- open in a browser: every email the system sends
                RabbitMQ UI          : %s   (login: guest / ******, default dev account)
                Redis                : %s   (docker exec -it <container> redis-cli, then: KEYS *)
                Jaeger (traces)      : %s   <- open in a browser: one trace per request, across all services

                Try:
                  curl -X POST localhost:8080/api/orders -H "Content-Type: application/json" \\
                       -d '{"customerName":"Dara","product":"Keyboard","quantity":2,"unitPrice":25.50}'
                  curl localhost:8080/api/orders/1          # CREATED -> PAYMENT_PENDING -> CONFIRMED (paymentId set)
                  curl localhost:8081/api/stock/Keyboard    # 100 -> 98
                  curl -X POST localhost:8080/api/orders/1/cancel   # compensation: stock back to 100
                  Mailpit now shows "Order #1 confirmed" and "Order #1 cancelled" for dara@customers.example
                  Step 7: GET /api/orders/1 twice: the 2nd answer comes from Redis (key order-service:orders::1)

                Step 5, the customer name picks the fake payment gateway's behaviour:
                  "declined"     -> 402: order REJECTED, stock released again (compensation)
                  "flaky-pay"    -> 503 once, then OK: retried, CONFIRMED
                  "slow-pay"     -> answers after 3 s, read timeout 2 s: retries, then stuck PAYMENT_PENDING + DLQ
                  "gateway-down" -> 503 always: circuit breaker opens, PAYMENT_PENDING + DLQ
                  curl localhost:8080/api/admin/payment-gateway   # circuit breaker state and counters

                Step 6, names starting with "sms-" get an SMS instead of an email:
                  "sms-dara"     -> SMS gateway answers 202 (see its /__admin/requests)
                  "sms-flaky"    -> 503 once, then 202: retried on the endpoint
                  "sms-down"     -> 503 always: 3 attempts, then notification-service.dlq (RabbitMQ UI)

                Step 8, import orders from a CSV file (Spring Batch; also runs every night at 02:00):
                  inbox: %s
                  put a file there, e.g. orders-001.csv:
                    external_ref,customer_name,product,quantity,unit_price
                    MP-1,Dara,Keyboard,1,25.00
                    MP-2,Sok,Mouse,0,9.90          <- quantity 0: skipped, recorded as a reject
                  curl -X POST localhost:8080/admin/order-imports/run     # counts + rejected lines per file
                  curl localhost:8080/admin/order-imports/1               # one run again, by its execution id

                Step 9, observability:
                  curl -i -X POST localhost:8080/api/orders ...     # the response header X-Trace-Id is the trace id
                  Jaeger: search service "order-service" (or paste the trace id). One trace: HTTP -> outbox ->
                    RabbitMQ -> inventory -> RabbitMQ -> order -> payment gateway, and -> notification -> SMS/email
                  the console log lines of all three services carry the same trace id: search for it
                  curl localhost:8080/actuator/prometheus           # orders_received_total, outbox_events_* ...
                  curl localhost:8080/actuator/health/readiness     # probes: liveness / readiness

                Step 10, contracts:
                  Swagger UI: %s/swagger-ui.html   and   %s/swagger-ui.html
                    (top right: "Orders (public contract)" / "Admin (internal)"; try a request from the page)
                  curl localhost:8080/v3/api-docs/orders    # = contracts/.../openapi/order-service.openapi.json
                  events: contracts/src/main/resources/contracts/asyncapi/*.asyncapi.json
                  order.confirmed is v2 now: see "total" and "eventVersion" in the RabbitMQ UI or the email text
                Press Ctrl+C to stop (containers are removed automatically).
                ==============================================================
                %n""".formatted(system.orderServiceUrl(), system.inventoryServiceUrl(), system.notificationServiceUrl(),
                system.paymentGateway.baseUrl(), system.smsGateway.baseUrl(), system.mailpit.webUrl(),
                system.rabbitManagementUrl(), system.redis.getHost() + ":" + system.redis.getMappedPort(6379),
                system.jaegerUrl(), ORDER_IMPORT_INBOX, system.orderServiceUrl(), system.inventoryServiceUrl());
        // The examples above are written for the default ports; show the ones actually in use.
        System.out.print(banner
                .replace("localhost:8080", "localhost:" + orderPort)
                .replace("localhost:8081", "localhost:" + inventoryPort)
                .replace("localhost:8082", "localhost:" + notificationPort));
        Thread.currentThread().join();
    }
}
