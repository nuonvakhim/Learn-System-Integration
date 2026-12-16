# System Integration — Learning Guide

## Project layout and how to run (since Step 4)

| Module | What it is | Port |
|---|---|---|
| `outbox/` | Shared infrastructure library (Transactional Outbox, auto-configured). No business code. | |
| `observability/` | Shared library (Step 9): tracing, metrics and health defaults for every service. No business code. | |
| `contracts/` | Published contracts (Step 10): OpenAPI + AsyncAPI JSON, and the checkers the tests use. Test-only. | |
| (Jaeger) | Trace viewer in Docker (Step 9); its URL is printed at startup | random |
| `order-service/` | Spring Boot app, owns the `orders` database | 8080 |
| `inventory-service/` | Spring Boot app, owns the `inventory` database | 8081 |
| `notification-service/` | Spring Integration app, no database: emails/SMS customers about their orders (Step 6) | 8082 |
| `system-tests/` | End-to-end tests of all services together + local launcher | |
| (fake payment gateway) | WireMock stub of an external API, in `order-service/src/testFixtures` (Step 5) | 8089 |
| (fake SMS gateway) | WireMock stub, in `notification-service/src/testFixtures` (Step 6) | 8090 |
| (Mailpit) | Fake SMTP server with a web UI, in Docker (Step 6); its URL is printed at startup | random |

Docker Desktop must be running.

```bash
./gradlew :system-tests:runLocalSystem      # whole system: 2x Postgres, RabbitMQ, Redis, Mailpit, fakes + 3 services
./gradlew test                              # all tests: each service alone + end-to-end
./gradlew :order-service:bootTestRun        # one service alone, with its own containers
./gradlew :inventory-service:bootTestRun
./gradlew :notification-service:bootTestRun
```

Steps 1–3 below describe what was built at the time. Their files moved in Step 4: the table there says where.

---

## Step 1 (done): Order Service — HTTP in, events out

```
 client ──HTTP POST──▶ OrderController ─▶ OrderService ──save──▶ Postgres (orders)
                                               │
                                               └─publish OrderCreatedEvent (JSON)
                                                          ▼
                                     RabbitMQ exchange "orders.events"
                                                          │ routing key "order.created"
                                                          ▼
                                     queue "order.created.confirmation" ──fail──▶ "...confirmation.dlq"
                                                          │
                                                          ▼
                                     OrderConfirmationListener ─▶ order.status = CONFIRMED
```

| Concept | Where |
|---|---|
| Synchronous integration (REST + validation) | `order/api/OrderController`, `CreateOrderRequest` |
| Asynchronous messaging (pub/sub, topic exchange) | `order/messaging/RabbitConfig`, `OrderEventPublisher` |
| Message contract (JSON, eventId) | `order/messaging/OrderCreatedEvent` |
| Consumer + idempotency | `OrderConfirmationListener`, `OrderService.confirm` |
| Poison message → dead-letter queue | product `"poison"`, `noInfiniteRequeue` bean |
| Dev infra in Docker, zero config | `src/test/.../TestcontainersConfiguration` |

### Run it
Docker Desktop must be running.

```bash
./gradlew bootTestRun          # starts Postgres, RabbitMQ, Redis containers + the app on :8080
./gradlew test                 # end-to-end tests against real containers
```

The RabbitMQ management UI URL is printed at startup (`RabbitMQ UI : http://localhost:<port>`).

```bash
curl -X POST localhost:8080/api/orders -H "Content-Type: application/json" \
     -d '{"customerName":"Dara","product":"Keyboard","quantity":2,"unitPrice":25.50}'
curl localhost:8080/api/orders/1          # status: CREATED -> CONFIRMED
# product "poison" -> watch the message land in order.created.confirmation.dlq in the UI
```

### Do these before moving on
1. In the RabbitMQ UI, find the exchange, binding, queue, and DLQ. Publish a message by hand.
2. Stop the listener (comment out `@RabbitListener`), create orders, and watch messages pile up. Turn it back on and see them drain. This is **temporal decoupling**.
3. Republish the same event twice and confirm the order is processed once (**idempotency**).
4. Read the comment in `OrderService.create` about the **dual-write problem** (fixed in Step 3).

---

## Step 2 (done): Retry & error handling

```
message ─▶ listener ─fail─▶ retry 1s ─▶ retry 2s ─▶ retry 4s ─still failing─▶ DLQ (+ x-exception-* headers)
poison (AmqpRejectAndDontRequeueException) ──── no retry ──────────────────▶ DLQ
DLQ ──POST /api/admin/dlq/replay?max=10──▶ back to "orders.events"
```

| Concept | Where |
|---|---|
| Bounded retry + exponential backoff, transient vs permanent errors | `RabbitConfig.listenerErrorHandling` (both services) |
| Failure reason on dead letters | `RepublishMessageRecoverer` (same bean) |
| Safe replay (ack only after republish + confirm), bounded batch | Since Step 4: `inventory-service` `DeadLetterReplayer`, `DeadLetterController` (:8081) |
| Tests | Since Step 4: `InventoryErrorHandlingIntegrationTest` (`flaky`, `poison`, replay) |

**Gotcha:** Boot applies a `ContainerCustomizer` only if exactly one bean exists. With two, neither is applied, silently.

**Check yourself:** What blocks while a stateless retry waits? Why is replay limited to the DLQ size at the start?
What happens if the app crashes between republish and ack?

---

## Step 3 (done): Transactional Outbox

```
POST /api/orders ─▶ BEGIN
                      INSERT orders
                      INSERT outbox_event (payload jsonb, published_at = null)
                    COMMIT                    ◀── both or neither: no dual write

OutboxRelay (every 500 ms) ─▶ BEGIN
                                SELECT ... WHERE published_at IS NULL FOR UPDATE SKIP LOCKED LIMIT 100
                                publish to RabbitMQ, wait for publisher confirms (max 5 s)
                                UPDATE published_at = now()
                              COMMIT          ◀── crash after confirm = sent again (at-least-once)
```

| Concept | Where |
|---|---|
| Schema owned by migrations; Hibernate only validates | `order-service/.../db/migration/order/`, `TestcontainersConfiguration` |
| Outbox write in the caller's transaction (`MANDATORY`) | `outbox` module: `Outbox`; `OrderEventPublisher` |
| Polling publisher, `SKIP LOCKED`, publisher confirms | `OutboxRelay`, `OutboxRepository`, `OutboxAutoConfiguration` (confirms) |
| Self-invocation gotcha (`@Transactional` ignored) | `TransactionTemplate` in `OutboxRelay` |
| Tests: atomic rollback, relay, broker down (`docker pause`) | `order-service` `OrderOutboxIntegrationTest` |

**Exercises**
1. In `psql`, run `select id, routing_key, payload->>'orderId', published_at from outbox_event;` (the payload is jsonb).
2. Pause RabbitMQ for **more than 5 s** (`docker pause <container>`), place an order, then unpause. Find
   `Outbox relay failed, will retry` in the log, then the duplicate delivery that `OrderService.confirm` ignores.
   The automated test pauses for only about 2 s: the relay simply waits for the confirm, so this rollback path is not covered by a test.
3. Add a scheduled cleanup that deletes rows with `published_at < now() - 7 days`.
4. Expose `countByPublishedAtIsNull()` as a metric (Micrometer gauge). An outbox that keeps growing is an alert.
5. Think about it: with 2 app instances and `SKIP LOCKED`, can events for the same order be published out of order?

**Running the main class against an existing database:** Flyway refuses to start on a non-empty schema with no
history table. Use a fresh database, or (once only) baseline it. `bootTestRun` always starts a fresh container.

---

## Step 4 (done): Second service — choreography saga

```
                       orders.events                                  inventory.events
 POST /api/orders ─▶ [order-service] ──order.created──▶ [inventory-service] ──stock.reserved──▶ [order-service]
  order: CREATED      (outbox)                          reserve stock (1 tx:    └─stock.rejected──▶  CONFIRMED / REJECTED
                                                        stock + decision + outbox)
 POST /orders/{id}/cancel ──order.cancelled──▶ release stock   ◀── compensation (undo a finished step)
  order: CANCELLED
```

No service calls the other, and no service reads the other's database. They only exchange events.

| Concept | Where |
|---|---|
| Multi-module build, shared settings in one place | `settings.gradle`, root `build.gradle`, `*/build.gradle` |
| **Database per service**; migrations in per-service folders | `db/migration/order`, `db/migration/inventory`, `FlywayConfigurationCustomizer` in each `*Application` |
| Shared library as a Boot **auto-configuration** (`@AutoConfigurationPackage`) | `outbox/OutboxAutoConfiguration`, `META-INF/spring/...AutoConfiguration.imports` |
| Choreography saga, pending state, idempotent handlers | `OrderService` (`onStockReserved`, `onStockRejected`, `cancel`), `OrderStatus` |
| Reserve without races (check-and-decrement in one SQL `UPDATE`) | `ProductStockRepository.reserve` |
| Idempotent consumer by primary key (one decision per order) | `StockReservation`, `V2__create_stock_reservation.sql` |
| Compensation | `OrderService.cancel` → `InventoryService.release` |
| **Tolerant reader**: each service has its own copy of the event, only the fields it reads | `order/messaging/Stock*Event`, `inventory/messaging/Order*Event` |
| Topology conventions: own exchange per publisher; consumer declares `<consumer>.<event>` queues | both `RabbitConfig` classes |
| Replay to the failed **queue**, not the exchange (other subscribers get no duplicates) | `inventory/messaging/DeadLetterReplayer`, `x-original-queue` header |
| Contract tests: each service tested alone, the test plays the other one with raw JSON | `OrderSagaIntegrationTest`, `InventorySagaIntegrationTest` |
| End-to-end through HTTP only | `system-tests/.../PlaceOrderSagaEndToEndTest`, `LocalSystem` |

**Gotchas found while building it**
- `AnonymousQueue` is auto-delete: RabbitMQ deletes it when its last consumer leaves, and every
  `rabbitTemplate.receive()` attaches a consumer and then removes it. Test helpers use an exclusive queue that is not auto-delete.
- Two Boot apps in one JVM share the classpath, so the default `db/migration` folder and `application.yaml` would be
  mixed up. That's why there are per-service migration folders and `--spring.config.name` for inventory in `LocalSystem`.

**Exercises**
1. Run `runLocalSystem`, place an order, and follow it in the RabbitMQ UI: which exchanges, queues and bindings carry it?
2. **Stuck saga:** order product `poison`. Inventory dead-letters the event, so the order stays `CREATED` forever.
   Add a saga timeout: a scheduled job in order-service that rejects orders still `CREATED` after N minutes
   (reason `TIMEOUT`). What must inventory do if the event is replayed after the timeout?
3. **Ordering:** cancelling is allowed only for `CONFIRMED` orders. Why? Sketch what breaks if `order.cancelled`
   overtakes `order.created`, and how a "cancelled before reserved" record in inventory would fix it.
4. Stop inventory (comment out its start in `LocalSystem`), place orders, and start it again. Nothing is lost.
   What does the client see in the meantime?
5. Add a field to `StockReservedEvent` (e.g. `warehouse`). Which tests fail? (None should: tolerant reader.)
   Now rename `orderId` and see which ones do.
6. Add a replay endpoint to order-service. Copy inventory's, or extract both into a shared library like `outbox`. Which is better?

---

## Step 5 (done): Calling external APIs (payment gateway)

```
stock.reserved ─▶ StockEventsListener ─▶ OrderPaymentStep
                   1. tx     CREATED → PAYMENT_PENDING                                (milliseconds)
                   2. no tx  PaymentGateway.charge                                    (≤ ~10 s worst case)
                               Retry          3 attempts, 200 ms → 400 ms ± 50 % jitter, technical errors only
                               └ CircuitBreaker  OPEN when ≥ 50 % of the last 10 calls failed (min 5), for 10 s
                                 └ Feign client  connect 1 s, read 2 s, header Idempotency-Key: order-<id>
                                     ──POST /v1/charges──▶ payment gateway (WireMock fake)
                   3. tx     → CONFIRMED (paymentId)   or   → REJECTED + order.cancelled ─▶ inventory releases stock
gateway unavailable → exception → Step 2 listener retry → order-service.dlq; the order stays PAYMENT_PENDING
```

| Concept | Where |
|---|---|
| Declarative HTTP client (OpenFeign), built in code | `order/payment/PaymentGatewayClient`, `PaymentGatewayConfiguration.paymentGatewayClient` |
| **Timeouts** on every call (Feign defaults: 10 s connect, **60 s** read) | `PaymentGatewayProperties` (all the numbers in one place), `Request.Options` |
| Classify failures by what to do next: approved / declined / retry / bug | `PaymentGatewayErrorDecoder`, `PaymentExceptions`, `PaymentResult` |
| **Bounded retry** with exponential backoff + jitter; only ONE retry layer (Feign's is off) | `PaymentGatewayConfiguration.paymentGatewayRetry` |
| **Circuit breaker**: fail fast while the gateway is down, give it room to recover | `PaymentGatewayConfiguration.paymentGatewayCircuitBreaker`, `GET /api/admin/payment-gateway` |
| **Idempotency key**: retrying a POST that may already have succeeded is safe | `Order.paymentIdempotencyKey`, `@RequestHeader("Idempotency-Key")` |
| No remote call inside a DB transaction | `OrderPaymentStep` (tx, call, tx) |
| Compensation after a later step fails (declined → release stock) | `OrderService.completePayment` → `OrderCancelledEvent` (new `reason` field; inventory ignores it: tolerant reader) |
| Fake external API with WireMock, shared via Gradle test fixtures | `order-service/src/testFixtures/.../FakePaymentGateway`, `java-test-fixtures` plugin |
| Tests: timeouts, attempt counts, breaker states, saga + DLQ, end-to-end compensation | `PaymentGatewayIntegrationTest`, `OrderSagaIntegrationTest`, `PlaceOrderSagaEndToEndTest` |

The fake gateway's behavior is chosen by the order's `customerName`:

| customerName | Fake gateway | Result |
|---|---|---|
| anything else | 201, `chargeId = ch_<Idempotency-Key>` | `CONFIRMED` |
| `declined` | 402 `INSUFFICIENT_FUNDS` | `REJECTED`, stock released |
| `flaky-pay` | 503 once (per restart/reset), then 201 | retried → `CONFIRMED` |
| `slow-pay` | 201 after 3 s (read timeout is 2 s) | 3 timeouts → `PAYMENT_PENDING`, message in the DLQ |
| `gateway-down` | 503 always | breaker opens → `PAYMENT_PENDING`, message in the DLQ |
| `bad-request` | 400 | no retry → DLQ at once |

**Gotchas found while building it**
- `@FeignClient(url = "${payment-gateway.url}")` resolves the placeholder while bean definitions are read. That is
  before a `DynamicPropertyRegistrar` registers the WireMock server's random port, so every call went to the
  default `localhost:8089` (connection refused). The fix is to build the client with `FeignClientBuilder` in a
  `@Bean` method, where the URL is read when the bean is created. (Another fix: `spring.cloud.openfeign.lazy-attributes-resolution=true`.)
- In Resilience4j, an exception that is *not* in `recordExceptions` counts as a **success** for the circuit breaker,
  not as "ignored". Here that's correct: a decline means the gateway is healthy.
- Retries multiply across layers. The listener retries 4 times, and each attempt retries the HTTP call 3 times, so up to 12 calls per
  message. In the "gateway down" test the circuit breaker cuts that to 5.
- If you use `@FeignClient(configuration = X.class)`, do **not** put `@Configuration` on `X`: component scanning
  would load it into the main context, and its beans would apply to every Feign client.

**Exercises**
1. Run `runLocalSystem`. Order three times as `gateway-down` and watch `curl localhost:8080/api/admin/payment-gateway`
   go `OPEN`. Wait 10 s, order as `Dara`, and watch it go `HALF_OPEN` and then `CLOSED`.
2. **Unknown outcome:** order as `slow-pay`. The fake *did* approve each attempt, 3 s later, but we had already timed out.
   A real gateway would have charged once (same idempotency key). How do you finish the order? Add a replay endpoint to
   order-service (Step 4, exercise 6), replay, and check WireMock's `http://localhost:8089/__admin/requests`: same key every time.
3. **Reconciliation:** instead of waiting for a replay, add a scheduled job that, for orders `PAYMENT_PENDING` for more
   than 5 minutes, asks the gateway `GET /v1/charges?reference=order-<id>` (add a stub) and completes them.
4. **Bulkhead:** set the listener concurrency to 10. What happens to order-service when the gateway is slow? Add
   `resilience4j-bulkhead` (Apache-2.0) to cap concurrent gateway calls at 3.
5. **Metrics:** publish the breaker's state with `resilience4j-micrometer` (Apache-2.0) and find it under `/actuator/metrics`.
6. **Time budget:** why isn't the charge made inside `POST /api/orders`? Work out the worst-case response time if it were.
7. Spring now recommends **HTTP interface clients** (`@HttpExchange` + `RestClient`) for new code; Spring Cloud OpenFeign
   is feature-complete. Rewrite `PaymentGatewayClient` with one. What replaces `Request.Options` and the `ErrorDecoder`?

---

## Step 6 (done): Spring Integration — Enterprise Integration Patterns

A third service, `notification-service`, tells customers what happened to their order. It has no `@RabbitListener`
and no database: the whole service is **one Spring Integration flow** (`notification/flow/NotificationFlows`).
Order-service now also publishes `order.confirmed` and `order.rejected`, and `order.cancelled` gained `customerName`.

```
[orders.events] order.confirmed | order.rejected | order.cancelled
   └▶ queue notification-service.order-events
        (1) Channel Adapter        Amqp.inboundAdapter                    AMQP message → Message<byte[]>
        (2) Idempotent Receiver    filter + MetadataStoreSelector          seen this message id? ──▶ notification.duplicates
        (3) Message Translator     OrderEventTranslator                    JSON + routing key → OrderEvent
        (4) Message Filter         OrderEvent::customerFacing              compensation, not news ──▶ notification.notForCustomers
        (5) Content Enricher       enrichHeaders("contact")                CustomerDirectory: email or SMS?
        (6) Message Translator     NotificationTemplates                   OrderEvent → Notification (customer words)
        (7) Content-Based Router   route(by contact channel)
              ├ EMAIL → SimpleMailMessage → Mail.outboundAdapter ──SMTP──▶ Mailpit
              └ SMS   → SmsRequest → Http.outboundGateway ──POST /v1/messages──▶ SMS gateway (WireMock) → log reply
                         (both outbound endpoints: RequestHandlerRetryAdvice, 3 attempts, transient errors only)
   any failure ─▶ error channel notification.errors ─▶ DeadLetterPublisher ─▶ notification-service.dlq
```

| Concept | Where |
|---|---|
| **Message Channel**: steps are joined by channels, not method calls | the DSL creates them between steps; named ones: `notification.duplicates`, `.notForCustomers`, `.errors` |
| **Channel Adapter**: the only part that knows the transport | `Amqp.inboundAdapter(...)` in `NotificationFlows.orderNotificationFlow` |
| **Idempotent Receiver** (the outbox delivers at least once) | `MetadataStoreSelector` + `SimpleMetadataStore` (in memory; Step 7 → Redis) |
| **Message Translator**, twice: wire → domain, domain → customer language | `OrderEventTranslator`, `NotificationTemplates` |
| **Message Filter** with a discard channel | `OrderEvent.customerFacing()` (a PAYMENT_DECLINED cancellation is internal) |
| **Content Enricher**: the event has a name, the flow needs an address | `CustomerDirectory` (a fake: `sms-*` names get SMS) |
| **Canonical model** between the steps | `Notification` |
| **Content-Based Router** with sub-flows | `.route(Notification.class, ..., r -> r.subFlowMapping(...))` |
| **Outbound adapter** (one-way) vs **outbound gateway** (request/reply) | `Mail.outboundAdapter` vs `Http.outboundGateway` |
| Endpoint **advice**: retry only the step that failed | `transientFailureRetry` (`RequestHandlerRetryAdvice`, Spring Framework 7 `RetryPolicy`) |
| **Dead Letter Channel** via the adapter's error channel | `DeadLetterPublisher` (original message + `x-exception-*`, `x-failed-component` headers) |
| Timeouts on SMTP and HTTP (CODE-002) | `NotificationProperties`, `NotificationFlows.mailSender`, `.smsGatewayRestClient` |
| See the flow | `GET localhost:8082/actuator/integrationgraph` (nodes = endpoints and channels, links = arrows) |
| Tests | `NotificationFlowIntegrationTest` (10, one per pattern), `PlaceOrderSagaEndToEndTest` (now checks the emails) |

Who gets what (the customer name decides, like Step 5):

| customerName | Channel | Fake SMS gateway | Result |
|---|---|---|---|
| anything else | email to `<name>@customers.example` | | email in Mailpit (open its URL from the startup banner) |
| `sms-<anything>` | SMS | 202 `QUEUED` | logged `SMS accepted by the gateway` |
| `sms-flaky` | SMS | 503 once (per reset), then 202 | retried on the endpoint, sent |
| `sms-down` | SMS | 503 always | 3 attempts, then `notification-service.dlq` |
| `sms-rejected` | SMS | 400 | no retry, DLQ at once |

**Gotchas found while building it**
- **Retry and idempotency fight each other.** A container-level retry (Step 2 style) redelivers the message to the start
  of the flow, where the Idempotent Receiver has already recorded its id, so the retry is dropped as a duplicate and the
  notification is lost. So the retry lives on the outbound endpoints (`advice(...)`), and the container has none.
  For the same reason `DeadLetterPublisher` removes the id from the store: otherwise a DLQ replay is a "duplicate" too.
- The idempotency record is written when a message *arrives*, not when it *succeeds*. If the service crashes mid-flow,
  the redelivery is dropped (at-most-once). With today's in-memory store a restart forgets everything, which hides
  that. It matters as soon as the store is shared (Step 7).
- Spring Integration's exception messages name the generated **handler** bean (`orderNotificationFlow.subFlow#1.http:outbound-gateway#0`),
  not the endpoint id you gave with `e.id("notification.sendSms")`. The integration graph and the retry log use the ids.
- Boot creates its `JavaMailSender` only if `spring.mail.host` is set *at startup*, which is too early for a
  Testcontainers port (the same timing trap as Step 5's `@FeignClient` URL). We build our own sender from `NotificationProperties`.
- All services share one classpath in `runLocalSystem`. The outbox and JDBC auto-configuration would give
  notification-service a database it doesn't have, so `LocalSystem` excludes them for it. As separate jars that can't happen.
- The outbox orders events by `created_at`. Two events written in the same transaction can tie, so a consumer must not
  rely on their order (here: `order.cancelled` and `order.rejected` for a declined payment).

**Exercises**
1. Run `runLocalSystem`, order as `Dara`, cancel it, and read both emails in Mailpit. Then order as `declined`: why
   is there only ONE email, although two events were published?
2. Open `localhost:8082/actuator/integrationgraph`. Find the filter's two outputs (the next step and the discard channel).
3. **Wire Tap:** add `.wireTap("notification.audit")` after the translator and a flow that counts events per type.
   What happens to the main flow if the audit flow throws?
4. **Aggregator:** the business wants one "daily summary" email to ops instead of an email per rejection. Add a
   sub-flow for `Rejected` events with `.aggregate(a -> a.correlationStrategy(m -> "ops").releaseStrategy(g -> g.size() >= 10)
   .groupTimeout(60_000).sendPartialResultOnExpiry(true))`. What happens to a half-full group if the service restarts?
   (Hint: the default message group store is in memory. Step 7.)
5. **Splitter:** let an order have several lines (`List<OrderLine>`). Use `.split(...)` to send one SMS per shipped
   line, then `.aggregate()` to know when all lines are done.
6. **Rewrite a listener:** turn inventory-service's `OrderEventsListener` into a DSL flow with `Amqp.inboundAdapter`.
   Which Step 2 behavior (retry → DLQ) do you have to rebuild, and where?
7. **Publish-Subscribe:** also notify a shipping partner on `order.confirmed` (HTTP POST). Use `routeToRecipients` or
   `publishSubscribeChannel`. Then think: if the shipping call fails after the email was sent, what does a retry
   resend? Compare with a second queue bound to `order.confirmed` (one queue per concern).

---

## Step 7 (done): Redis — a cache, a shared memory, and why it isn't a broker

Redis does three jobs here. Each one teaches a different guarantee.

**1. Cache for `GET /api/orders/{id}` (order-service), cache-aside**
```
GET ─▶ OrderQueries.find  @Cacheable ─▶ Redis "order-service:orders::42" ── hit ──▶ answer, no SQL
                                              │ miss
                                              ▼
                                      Postgres → OrderResponse (DTO) → Redis, TTL 10 min → answer
OrderService.beginPayment / completePayment / onStockRejected / cancel
       @CacheEvict ─▶ DEL the key, AFTER the transaction commits (transactionAware)
```

**2. Idempotency store (notification-service)**: Step 6's in-memory `SimpleMetadataStore` is replaced by
`IdempotencyStore`, shared by all instances and kept across restarts:
```
arrive   SET notification-service:processed:<id> IN_PROGRESS NX EX 5m   taken? → duplicate (unless redelivered)
sent     SET ... DONE EX 7d                                         (MarkProcessedAdvice on the sending endpoints)
filtered SET ... DONE EX 7d                                         (notForCustomersFlow)
failed   DEL ...                                                    (DeadLetterPublisher: a DLQ replay must get through)
```

**3. Pub/sub vs RabbitMQ**: a learning test (`RedisVsRabbitMqLearningTest`) shows what happens to a message nobody is
listening for:

| | Redis pub/sub | Redis Streams | RabbitMQ queue |
|---|---|---|---|
| Receiver offline when sent | **lost** (`PUBLISH` returns 0 receivers) | kept in the stream | kept in the queue |
| Acknowledgement / redelivery | none | `XACK` per consumer group; pending entries can be claimed | ack per message, redelivered if the consumer dies |
| Routing (topic, fan-out, DLX) | channel name / pattern only | none (one stream = one log) | exchanges, bindings, dead-lettering |
| Good for | live, lossy signals (refresh a dashboard, clear local caches) | event log, replay, lightweight queues | business events that must arrive (our saga) |

| Concept | Where |
|---|---|
| Cache the **DTO, not the entity** (a cached entity is detached; changes to it are lost) | `OrderQueries` (separate bean: `@Cacheable` needs the proxy, see below) |
| **TTL** as the safety net for missed evictions | `OrderCacheConfiguration.ORDERS_TTL` |
| Evict **after commit** (`transactionAware()`) | `OrderCacheConfiguration.orderCache` |
| JSON values typed to one class, not Java serialization | `JacksonJsonRedisSerializer<OrderResponse>` |
| **Key namespaces** in a shared Redis | `order-service:orders::<id>`, `notification-service:processed:<id>` |
| **The cache is optional**: Redis errors become cache misses | `OrderCacheConfiguration.errorHandler` (`LoggingCacheErrorHandler`) |
| **Timeouts** (CODE-002): Lettuce waits 60 s per command by default | `redisCommandTimeout` / `redisConnectTimeout` (500 ms) in both services |
| Atomic "claim" with `SET NX EX` | `IdempotencyStore.claim` |
| Mark DONE only after success: a custom endpoint advice | `MarkProcessedAdvice` |
| Cache hit/miss metrics | `enableStatistics()` → `/actuator/metrics/cache.gets` |
| Tests | `OrderCacheIntegrationTest` (4), `RedisVsRabbitMqLearningTest` (3), `NotificationFlowIntegrationTest` (+4 Redis) |

**Gotchas found while building it**
- **Self-invocation:** `@Cacheable` and `@CacheEvict` work through a proxy, like `@Transactional`. A call from inside the same
  bean skips the cache. That's one reason the cached read lives in `OrderQueries`, not in `OrderService.get()`.
  The other reason: `get()` must keep returning a *managed* entity, because the saga changes it.
- **Writes that bypass the service are invisible to the cache.** An SQL update, a script or another app changes the database,
  and nobody evicts: the test shows the stale answer until the key is deleted or the TTL ends.
- **Evicting before commit is a race:** another request can read the *old* row and put it back into the cache, where
  it stays for the full TTL. `transactionAware()` moves the eviction after the commit. A smaller race remains (a read
  that started before the commit can still put an old value back after it), which is why the TTL is short.
  **Step 9 update:** the end-to-end test hit exactly this race (a stale `PAYMENT_PENDING` for 10 minutes). Pending
  orders are no longer cached at all (`OrderQueries`, `unless = "#result.status().isPending()"`); see Step 9.
- A cache **error** must not become an outage. Without the error handler, a Redis hiccup turns every `GET` into a 500.
  But a failed *evict* is logged and skipped, so that entry stays stale until its TTL (another reason for a short TTL).
- Spring Integration's `RedisMetadataStore` keeps all ids in ONE Redis hash with no per-entry expiry, so it grows forever.
  That's why `IdempotencyStore` uses one key per message with `EX`.
- "Seen on arrival" (Step 6) loses a message when the process crashes mid-flow: the redelivery looks like a duplicate.
  Two states (IN_PROGRESS, DONE) plus RabbitMQ's `redelivered` flag fix that. Look at the cost: if a consumer only *lost
  its connection* and keeps running, both copies are sent. At-least-once never fully goes away; the SMS gateway's
  Idempotency-Key is the last line of defence.
- If Redis is down, notification-service can't check for duplicates. It **fails closed**: the message goes to the
  DLQ instead of risking a double email. The cache in order-service **fails open**: it reads the database. The right
  choice depends on what a failure costs.

**Exercises**
1. Run `runLocalSystem`, place an order, and `GET` it twice. In the Redis container: `redis-cli KEYS '*'`,
   `GET order-service:orders::1`, `TTL order-service:orders::1`. Then cancel it and look again.
2. Find the hit ratio: `curl localhost:8080/actuator/metrics/cache.gets?tag=result:hit`. (Expose the endpoint first, in code.)
3. Stop the Redis container while the system runs (`docker stop`). What do `GET /api/orders/1` and a new order do?
   What happens to notifications? Start Redis again: what's in `notification-service.dlq`?
4. **Cache stampede:** 100 requests for the same uncached order arrive at once. How many hit Postgres? Try
   `@Cacheable(sync = true)` and explain what it does (and doesn't do across two instances).
5. Make the order-service list endpoint (`GET /api/orders`) cacheable. Why is it much harder to evict correctly?
6. Use Redis pub/sub for something where loss is fine: when an order changes, publish `order-changed:<id>` so that a
   second order-service instance clears a local in-memory cache (two-level cache). What happens if a message is lost?
7. Replace the `IN_PROGRESS` takeover rule with Redis Streams: publish notifications to a stream and process them with a
   consumer group. Compare with RabbitMQ: who retries, who dead-letters, how do you see what's stuck (`XPENDING`)?

---

## Step 8 (done): Batch / file integration — import orders from a partner's CSV

Not every partner sends events or calls your API. Many systems (banks, marketplaces, government) exchange **files**:
a file arrives at night, it is processed in bulk, and a report of rejected lines goes back. Spring Batch solves
the hard parts: thousands of lines, a crash halfway, bad lines, and running the same file twice.

**The flow** (package `order.batch`, Flyway `V5` = Spring Batch's tables, `V6` = `orders.external_ref` + rejects table)
```
partner ──▶ import/inbox/orders-2026-12-15.csv           (nightly at 02:00, or POST /admin/order-imports/run)
                │
   OrderImports: one JOB INSTANCE per file (job parameter "file" = its path)
                │
   importOrdersStep, chunks of 10 lines, ONE transaction per chunk:
   │ READ     FlatFileItemReader + ImportedOrderLineMapper    bad CSV       ─▶ read skip    ─┐
   │ PROCESS  ImportedOrderProcessor (the API's validation)   invalid       ─▶ process skip ─┼─▶ order_import_reject
   │          ...already imported?  ─▶ return null = FILTERED (not an error)                   │   (REQUIRES_NEW)
   │ WRITE    ImportedOrderWriter → OrderService.importOrder  duplicate ref ─▶ scan, write skip ┘
   │          (order + OrderCreated outbox row: the imported order joins the saga like an API order)
   │ COMMIT   orders + outbox rows + the reader's position ("read.count", BATCH_STEP_EXECUTION_CONTEXT)
                │
   COMPLETED ──▶ file moved to import/processed/
   FAILED (more than 5 bad lines, DB down...) ──▶ file stays; fix it, the next run RESTARTS after the last commit
```

**Skip, retry, filter, restart: four different answers to "something is wrong"**

| Situation | Answer | Configured by |
|---|---|---|
| One line is bad (does not parse, breaks a rule, duplicate) | **Skip** it, record it, carry on | `.skip(...)` + `ImportRejectRecorder` |
| Too many lines are bad (the whole file is suspect) | **Fail** the run | `.skipLimit(5)` |
| The moment is bad (lock timeout, dropped connection) | **Retry** the same item | `.retry(TransientDataAccessException).retryLimit(3)` |
| The line was already imported | **Filter** (processor returns `null`): not an error | `ImportedOrderProcessor` |
| The run failed or the JVM died | **Restart**: same job instance, continue after the last commit | `JobOperator.restart` / start the same file again |

**How "exactly once" is built from three layers**
1. File level: the file path is an *identifying* job parameter. A COMPLETED file can't run again (`JobInstanceAlreadyCompleteException`).
2. Chunk level: the orders and the reader's position commit in the **same** transaction. After a crash, either both or
   neither happened, so a restart never re-reads a committed line.
3. Line level: `external_ref` is UNIQUE, and the processor filters refs that exist. A re-sent file (new name) is harmless.

| Concept | Where |
|---|---|
| Chunk-oriented step (Spring Batch 6 `ChunkOrientedStepBuilder`) | `OrderImportJobConfiguration.importOrdersStep` |
| `@StepScope` + late binding `#{jobParameters['file']}` | `importedOrderReader`, `ImportRejectRecorder` (`#{stepExecution}`) |
| Job parameter validation | `DefaultJobParametersValidator` (requires `file`) |
| Line number + raw line in errors (`FlatFileParseException`) | `ImportedOrderLineMapper`, `ImportRejectRecorder.onSkipInRead` |
| Same validation rules as the REST API | `ImportedOrderProcessor` (jakarta `Validator` on `CreateOrderRequest`) |
| Flush inside the writer so DB errors are skippable | `OrderService.importOrder` (`saveAndFlush`, `MANDATORY`) |
| Job state in the database (restartable) | `V5__create_spring_batch_tables.sql` (copied from the Spring Batch jar) |
| Nightly schedule from properties, "-" disables it | `NightlyOrderImport` (`SchedulingConfigurer`) + `OrderImportProperties.cron` |
| File handling: inbox → processed, failed files stay | `OrderImports.importInbox` |
| Operations: run now, see a run with its rejects, restart | `OrderImportController` (`/admin/order-imports`) |
| Don't run jobs at startup | `@SpringBootApplication(excludeName = "...BatchJobLauncherAutoConfiguration")` |
| Tests | `OrderImportJobIntegrationTest` (6) |

**Gotchas found while building it**
- **The default transaction manager does nothing.** `new StepBuilder(...).chunk(10)` uses a
  `ResourcelessTransactionManager` unless you call `.transactionManager(...)`. The job still "works", but a chunk is no
  longer atomic, and the reader position can be saved without the orders, or the reverse.
- **Flush inside the writer.** JPA delays the INSERT until commit. A duplicate key would then fail at *commit*, outside
  the writer, where Spring Batch can't skip it: the whole step fails. `saveAndFlush` makes it fail inside `write()`.
- **A failed chunk write is "scanned".** The chunk rolls back, and its items are written again **one per transaction**
  to find the bad one. Each item is processed again too, which is how the second copy of a duplicate becomes *filtered*
  (the first copy is now committed). Expect a Hibernate `ERROR ... duplicate key` log line: it is the scan at work.
- **Skip listeners run inside the chunk transaction**, which can still roll back after the skip (a scan, or the skip
  limit). Rejects written there would vanish, so `ImportRejectRecorder` uses `REQUIRES_NEW`. Consequence: the rejects
  table is a *log per execution*. A failed run's rejects stay even after the file is fixed and the restart imports them.
- **Restart counts lines.** The reader saves "N lines done", not "up to MP-1050". Fix bad lines **in place**. Delete or
  insert a line, and the restart skips a good line or reads one twice (the unique `external_ref` catches the second).
- `read` does not include lines that failed to parse (they are counted as skips): 6 lines, 2 unparsable → `read=4`.
- **Boot runs every `Job` bean at startup** (`JobLauncherApplicationRunner`). Fine for a one-shot batch app; in a
  service, a job without its `file` parameter fails at startup. Excluded in `OrderServiceApplication`.
- On PostgreSQL, Boot does **not** create the `BATCH_*` tables (`initialize-schema` defaults to embedded databases only).
  They are a Flyway migration. When you upgrade Spring Batch, check its release notes for a schema migration script.
- Retrying a database write inside the chunk transaction rarely helps on PostgreSQL: after an error, the transaction is
  aborted, so the retry fails too. Retry is for transient errors in a *read* or a *remote call*. For a database outage,
  the real recovery is **restart**.
- Spring Batch 6 moved packages (`core.job.Job`, `core.step.Step`, `infrastructure.item.*`) and deprecated
  `JobLauncher`, `JobExplorer`, `getInstanceId()`/`getJobExecutionId()` in favour of `JobOperator`, `JobRepository`, `getId()`.

**Exercises**
1. Run `runLocalSystem`. Drop a CSV in the inbox printed in the banner and `POST /admin/order-imports/run`. Watch the
   imported orders go through the saga (CONFIRMED, emails in Mailpit). Then look at the job tables:
   `select * from batch_step_execution` (read/write/filter/skip/commit/rollback counts) and
   `select short_context from batch_step_execution_context` (the reader's `read.count`).
2. Make a file with 7 bad lines among 30. Run it (FAILED), fix the lines in place, run again. Which execution id does the
   restart get? Which lines are read? Now try deleting a bad line instead of fixing it. What goes wrong?
3. Kill the JVM in the middle of a big file (10 000 lines, `Thread.sleep` in the writer). Restart the app: the execution
   is stuck `STARTED`. Why can't Spring Batch tell it is dead? Use `JobOperator.recover(...)` (Spring Batch 6), then restart.
4. Write the **reject report** back to the partner: a second step that writes `order_import_reject` rows of this
   execution to `import/outbox/<file>.rejects.csv` (`JdbcCursorItemReader` + `FlatFileItemWriter`). Why must the
   writer be restartable too?
5. Make the job faster: a `taskExecutor` on the step (multi-threaded). What breaks? (Hint: `FlatFileItemReader` is not
   thread-safe, and the restart position means nothing with several threads.) Read about partitioning instead.
6. Two instances of order-service at 02:00: both scan the same inbox. What does Spring Batch prevent, and what doesn't
   it? Add a lock (ShedLock, Apache-2.0, or a Postgres advisory lock) and explain which one you would choose.
7. A partner sends a fixed-width file instead of CSV (columns by position, as banks often do). Change only the line
   mapper (`FixedLengthTokenizer`): nothing else in the job should change.

---

## Step 9 (done): Observability — following one request across every system

With one service, a stack trace tells you what went wrong. With three services, a broker, two outboxes and two
external gateways, the question becomes: *which* request, and where did it go? Observability answers it in three ways:

| Signal | Answers | Here | Where it goes |
|---|---|---|---|
| **Traces** | "What happened to *this* request, hop by hop, and how long did each hop take?" | Micrometer Tracing → OpenTelemetry | OTLP → Jaeger (LocalSystem) |
| **Logs** | "What did the code say while handling it?" | every line carries `[traceId-spanId]` | console (grep the trace id) |
| **Metrics** | "How is the system doing *overall*: rates, latencies, backlogs?" | Micrometer | `/actuator/prometheus` (pulled) |
| **Health** | "Should this instance be restarted / receive traffic?" | Actuator | `/actuator/health/liveness`, `/readiness` |

**One trace id, every hop** (the end-to-end test checks each arrow)
```
client ──traceparent: 00-T-…──▶ order-service  POST /api/orders           response header X-Trace-Id: T
                                   │ transaction: order + outbox row + trace_headers {"traceparent":"00-T-…"}
                                   ▼  (later, relay thread: continues T from the column)
                               RabbitMQ order.created  [traceparent: 00-T-…]
                     ┌─────────────┴──────────────────────────┐
                     ▼                                        ▼
             inventory-service (listener, T)          notification-service (SI adapter, T)
               outbox → stock.reserved [T]                → RestClient ──traceparent T──▶ SMS gateway
                     ▼
             order-service (listener, T) → Feign ──traceparent T──▶ payment gateway
               outbox → order.confirmed [T] → notification-service (T) → email
```

**How the trace crosses each boundary, and what it took**

| Boundary | Mechanism | What we had to do |
|---|---|---|
| HTTP in | Spring MVC observation reads `traceparent` | nothing (Boot) |
| HTTP out (Feign) | client observation writes `traceparent` | add `feign-micrometer` (optional in Spring Cloud OpenFeign) |
| HTTP out (RestClient) | same | use Boot's injected `RestClient.Builder`, not `RestClient.builder()`; Boot 4: `spring-boot-starter-restclient` |
| RabbitMQ send / `@RabbitListener` | template / listener observation | switch them on (`spring.rabbitmq.template/listener.*.observation-enabled`) |
| Spring Integration AMQP adapter | adapter observation + header mapper | `@EnableIntegrationManagement(observationPatterns)` **and** let `traceparent` through the header mapper |
| **Transactional Outbox** (DB, another thread, later) | nothing: a table has no headers | store the context in `outbox_event.trace_headers`, continue it in the relay (`OutboxTracing`) |
| Spring Batch chunk | Boot sets the ObservationRegistry on jobs and steps | nothing: imported orders' events carry the job's trace |

| Concept | Where |
|---|---|
| A **shared library** of defaults for all services (a mini "platform starter") | `observability/` (`ObservabilityDefaults` EnvironmentPostProcessor, `ObservabilityAutoConfiguration`) |
| W3C `traceparent` propagation (`00-<traceId>-<spanId>-<flags>`) | every boundary above |
| Inject / extract a context by hand (`Propagator`) | `OutboxTracing` |
| Trace id in the HTTP response | `TraceIdResponseHeaderFilter` (`X-Trace-Id`) |
| Log correlation `[traceId-spanId]` | Boot (`LogCorrelationEnvironmentPostProcessor`), nothing to do |
| Business metrics, counted **after commit** | `OrderMetrics` (`orders.received`, `orders.status.changes`) |
| Outbox lag: pending (gauge), published (counter), delay (timer + histogram) | `OutboxMetrics` |
| Common tag `application=<service>` | `management.metrics.tags.application` in `ObservabilityDefaults` |
| Liveness vs readiness probes | `management.endpoint.health.probes.enabled` |
| Trace viewer | Jaeger 2 in `LocalSystem` (OTLP HTTP on 4318, UI on 16686) |
| Tests | `OrderObservabilityIntegrationTest` (5), inventory (+1), notification (+1), end-to-end (+2, incl. Jaeger's API) |

**Gotchas found while building it**
- **Every hand-built client is a hole in the trace.** `RestClient.builder()` (static), `new RestTemplate()`, a Feign
  client without `feign-micrometer`: they work, but send no `traceparent`, and the trace silently stops there. Use the
  builders Boot injects. Two such holes were in this project.
- **Spring Integration drops custom AMQP headers on purpose** (since 5.5.23): they come from whoever published the
  message, so they are not trusted. The flow started a *new* trace until we let exactly `traceparent`, `tracestate` and
  `baggage` through. Trust boundaries apply to headers too.
- **The outbox breaks the trace.** The relay runs on its own thread, later. Anything that hops through a database
  (outbox, batch, a job queue table) must store the context and restore it, the same way a message header carries it.
- **Spring Boot tests turn metric export off**: there is no `/actuator/prometheus` in a `@SpringBootTest` (only an
  in-memory registry) unless the class has `@AutoConfigureMetrics`. The end-to-end test, which runs real applications,
  checks Prometheus.
- **Prometheus renames meters.** `orders.created` became `orders_total`: `_created` is a reserved OpenMetrics suffix
  and is stripped. A `baseUnit("events")` is appended to the name (`outbox_events_pending_events`). Check the real
  output before you build a dashboard on a name.
- **Count after commit.** A counter incremented inside a rolled-back transaction counts an order that never existed
  (`businessCountersCountOnlyCommittedOrders`).
- **Cardinality:** never tag a metric with an order id, a customer name or a URL with ids in it: one time series per
  value. That detail belongs in traces and logs.
- **Defaults that surprise:** sampling is 10% (we set 100% for learning); the OTLP *metrics* registry pushes to
  `localhost:4318` every minute even with no collector (excluded in `observability/build.gradle`); the outbox relay's
  `@Scheduled` tick would create two empty traces per second (`management.observations.enable.tasks.scheduled.execution=false`).
- **Observability found a real bug.** The new end-to-end test failed once: an order stayed `PAYMENT_PENDING` although
  the logs said "confirmed". Grepping its trace id showed a GET loading the order *during* the payment's commit, then
  putting the old value into Redis *after* the eviction: the race described in Step 7. Pending orders are no longer
  cached (`OrderQueries`).
- **Liveness ≠ health.** Liveness and readiness don't include the database or RabbitMQ: if the broker is down, restarting
  every instance (liveness) fixes nothing, and the outbox keeps the events safe. `/actuator/health` still shows them.
- One JVM, several apps (LocalSystem): the application name in the log lines is the last app started, for every line.
  Logback is configured once per JVM. In production each service has its own JVM and its own name.

**Exercises**
1. Run `runLocalSystem`, place an order with `curl -i`, copy `X-Trace-Id`, and open it in Jaeger. Find the gap between
   the HTTP span and "outbox publish order.created": that is the outbox delay. Compare it with `outbox.delay.ms` on the span.
2. Place a `slow-pay` order. In Jaeger, where does the time go? How many payment attempts do you see, and why?
3. Stop RabbitMQ (`docker stop`) for 30 s while placing orders. Watch `outbox_events_pending` and the max of
   `outbox_events_delay_seconds` in `/actuator/prometheus`. Write the alert rule you would want (PromQL).
4. Import a CSV (Step 8) and find the batch job in Jaeger. Do the imported orders' saga spans belong to the job's trace?
   Is one trace for 10 000 orders a good idea? Read about span *links* as the alternative.
5. Add a **baggage** field `customer.tier` (`management.tracing.baggage.remote-fields`) set in order-service, and log it
   in notification-service without passing it in any event. What are the risks of baggage (size, privacy)?
6. Add a `DeadLetterPublisher` assertion: does the DLQ message keep the trace? Why does that matter for a replay?
7. Swap Jaeger for an OpenTelemetry Collector that forwards to Jaeger *and* prints to its console. Which settings in the
   services change? (Answer: none but the endpoint. That is the point of OTLP.)

---

## Step 10 (done): Contracts — change a service without breaking the others

Nine steps built integrations. Each one is a promise between two teams: "this URL takes this JSON", "this event has
these fields". Step 10 writes those promises down as files (**contracts**) and makes the build fail when the code
breaks one. The lesson isn't the file formats. It is how to **change** a service once other people depend on it.

| Contract | Format | Style | File (module `contracts/`) |
|---|---|---|---|
| order-service REST API | OpenAPI 3.1 | **code-first**: springdoc generates it from the controllers; the published copy is committed | `contracts/openapi/order-service.openapi.json` |
| inventory-service REST API | OpenAPI 3.1 | code-first | `contracts/openapi/inventory-service.openapi.json` |
| order events (`orders.events`) | AsyncAPI 3.0 | **design-first**: written by hand, the code is tested against it | `contracts/asyncapi/order-events.asyncapi.json` |
| inventory events (`inventory.events`) | AsyncAPI 3.0 | design-first | `contracts/asyncapi/inventory-events.asyncapi.json` |

All four are JSON (not YAML), so they stay clear of the `*.yaml` secrets rule (SEC-001) and need no exception.

**Who checks what** (every arrow is a test)
```
                    order-events.asyncapi.json                 inventory-events.asyncapi.json
                    (schemas + examples)                       (schemas + examples)
   producer test ──▶ every event order-service SENDS     producer test ──▶ every event inventory SENDS
   (OrderContractTest)  must match, closed: no                (InventoryContractTest)
                        undocumented field
   consumer tests ◀── the EXAMPLES are published to:     consumer test ◀── the EXAMPLES drive order-service's saga
                        inventory (InventoryContractTest)                    (OrderContractTest)
                        notification (NotificationContractTest, v1 AND v2)
   contracts module: every example matches its schema; v2 is a compatible evolution of v1 (AsyncApiContractTest)

   /v3/api-docs/orders ──▶ PublishedOpenApi.verify ──▶ breaking change?  fail, always
                                                    └─▶ compatible change not published yet?  fail, until -PupdateContracts
```

**What "breaking" means** (`SchemaCompatibility`, `OpenApiCompatibility`). It depends on who writes the data:

| Change | Data we **send** (response, event) | Data we **receive** (request body) |
|---|---|---|
| add an optional field | compatible (tolerant readers ignore it) | compatible |
| add a **required** field | compatible (it's always there) | **breaking**: old clients don't send it |
| remove a field / change its type | **breaking** | **breaking** for a type change; a removed field would be silently ignored: flagged here too |
| make a required field optional | **breaking**: readers relied on it | compatible |
| remove an enum value | compatible-ish | **breaking**: clients still send it |
| add an enum value | ⚠ not flagged, but can break clients with an exhaustive `switch` | compatible |
| remove a path / operation, add a required parameter | — | **breaking** |

**Event versioning: order.confirmed v1 → v2 without breaking anyone (expand / migrate / contract)**

v1 had `totalPrice` and an *implicit* currency. v2 says it: `total: {amount, currency}`.
```
            order-service sends                 consumers read                          status
1 EXPAND    totalPrice + total + eventVersion:2  v1 readers: totalPrice (ignore the rest)  ← we are here
2 MIGRATE   (same)                               notification: total, else totalPrice+USD  ← done (OrderEvent.Confirmed)
3 CONTRACT  total only (eventVersion 3)          everyone reads total                      later; a breaking change:
                                                                                           AsyncApiContractTest shows the checker flags it
```
No consumer had to be deployed at the same time as order-service. The consumer reads **both** versions forever (or
until no v1 message can exist any more), because v1 messages can still arrive after the producer moved on: from a
queue, the **dead-letter queue** (Step 2 replay), or the **outbox** (Step 3).

| Concept | Where |
|---|---|
| OpenAPI generated from code; groups: public contract vs internal admin | `OpenApiConfig` (both services), `/v3/api-docs/orders`, `/v3/api-docs/stock`, `/v3/api-docs/admin` |
| Swagger UI | `/swagger-ui.html` (validator badge off: no call to validator.swagger.io) |
| Annotations only add words; paths and schemas come from the code | `OrderController`, `CreateOrderRequest`, `OrderResponse` (`requiredMode = REQUIRED`) |
| Published contract + "no unpublished change" rule | `PublishedOpenApi.verify`, `./gradlew test -PupdateContracts` |
| Breaking-change rules (REST and events share them: both are JSON Schema) | `SchemaCompatibility`, `OpenApiCompatibility` |
| AsyncAPI document: channels = routing keys, AMQP bindings, messages, schemas, examples | `contracts/asyncapi/*.asyncapi.json` |
| JSON Schema validation, closed for producers / open for consumers | `AsyncApiContract.validate(..., Reader.PRODUCER / CONSUMER)` (networknt json-schema-validator) |
| One channel, two message versions; the producer's `send` operation names the current one | `order.confirmed`: `OrderConfirmedV2`, `OrderConfirmedV1` |
| Expand phase in the producer | `OrderConfirmedEvent` (`eventVersion`, `total`, deprecated `totalPrice`) |
| Tolerant, version-agnostic consumer ("check the field, not the number") | `OrderEvent.Confirmed.amountPaid()` |
| Tests | `contracts` (22), `OrderContractTest` (5), `InventoryContractTest` (3), `NotificationContractTest` (3), end-to-end (+1, plus "USD" in the email) |

**Run it**
```bash
./gradlew test                                   # contracts are checked with everything else
./gradlew :order-service:test -PupdateContracts  # publish a COMPATIBLE API change into contracts/, then review the diff
```
Change something and watch: rename `OrderResponse.paymentId`, add `@NotNull` to a new `CreateOrderRequest` field, or
remove `totalPrice` from `OrderConfirmedEvent`. Each fails with a sentence saying who would break.

**Gotchas found while building it**
- **The first generated contract was wrong in four places**, and nobody would have noticed without reading it: error
  responses (400/404/409) claimed to return an `OrderResponse` (springdoc reuses the return type: `content = @Content`
  removes it); every response was `*/*` (no `produces`); nothing in the response was `required` (so clients could rely
  on nothing); operationIds were the Java method names (`get`, `list`), so renaming a method would rename a generated
  client's method. **Code-first still needs someone to design the contract.**
- **The checker caught the author.** Making `CreateOrderRequest.quantity` required after the first publish failed with
  "newly required: existing clients don't send it". It was fine only because that contract had never been released.
- **`required` means opposite things** for requests (the client must send it) and responses (the client may rely on
  it). A schema used in both directions can't change either way. Keep request and response types separate (as here).
- **A schema checker can't see semantics.** `totalPrice` meant "USD"; moving to another currency with the same field and
  type passes every check and breaks every consumer. That is why v2 adds a *new* field instead of reinterpreting one.
- **Don't version by number alone.** The consumer checks whether `total` is there, not `eventVersion == 2`: a v3 that
  keeps `total` works unchanged. The version field is for humans, logs and routing, not for `if` statements.
- **Examples are part of the contract.** Consumer tests publish the producer's examples, so a wrong example would teach
  every consumer the wrong thing; `AsyncApiContractTest` validates every example against its own (closed) schema.
- **The old tests used incomplete JSON.** Order-service's saga tests publish `stock.reserved` with only `eventId` and
  `orderId`: valid for order-service (tolerant), but not what inventory sends. Contract tests use the documented shape.
- javac rejects a Javadoc `@deprecated` tag on a record component ("record components cannot have modifiers"); use
  `@Deprecated` with a plain comment.
- `-PupdateContracts` writes into `contracts/src/...`, not `build/`: the file is source, reviewed in the pull request.

**Exercises**
1. Do the **contract** phase: stop sending `totalPrice`. Which test fails first, and what does it say? What must be
   true in production before you may merge it (hint: queues, DLQ, outbox, every consumer's version)?
2. Add `GET /api/orders?status=CONFIRMED` (an optional query parameter). Run the tests, then `-PupdateContracts`. Read the
   diff. Now make the parameter required: what happens?
3. Add a new `OrderStatus` value `SHIPPED`. The checker says compatible. Is it? Write the client `switch` it breaks, and
   decide how you would announce such a change.
4. Introduce `/api/v2/orders` whose response nests the price as `total {amount, currency}`, keeping `/api/orders`.
   Publish both. How long do you keep v1, and how do you find out who still calls it (Step 9 metrics: `uri` tag)?
5. Put the event version in an AMQP header (`x-event-version`) instead of the payload. What changes for the
   consumers, the DLQ replay, and the AsyncAPI document (`headers` on the message)?
6. Delete `quantity` from the `StockReserved` example in inventory-events.asyncapi.json. Which tests fail, in which
   modules? Then also delete `quantity` from the schema's `required` list. Now nothing fails, although consumers can
   no longer rely on `quantity`: the AsyncAPI documents are not compared with their previous version, as the REST
   contract is. Close the gap: keep a released copy of each document and run `SchemaCompatibility` on every message.
7. Run oasdiff (Apache-2.0, a single binary) against `order-service.openapi.json` and a changed copy. Compare its
   findings with `OpenApiCompatibility`. Which rules does our teaching-sized checker miss?

---

## Roadmap (each step uses dependencies already in `build.gradle`)

| # | Topic | What to build | Key lesson |
|---|---|---|---|
| 2 | **Retry & error handling** | Bounded retry with exponential backoff before DLQ; endpoint to replay DLQ messages | At-least-once delivery, poison messages, never retry forever |
| 3 | **Transactional Outbox** | Save event to an `outbox` table in the same DB transaction; a poller publishes it. Replace `hbm2ddl=update` with Flyway migrations | Fix the dual-write problem; reliable event publishing |
| 4 | **Second service** | Split into multi-module Gradle: `order-service` + `inventory-service`. Inventory reserves stock and replies `StockReserved` / `StockRejected` | Choreography saga, eventual consistency, compensation |
| 5 | **Calling external APIs** | OpenFeign client to a fake "payment gateway" (WireMock stub). Add connect/read **timeouts**, bounded retries, circuit breaker | Failure isolation and timeouts (see CODE-002) |
| 6 | **Spring Integration (EIP)** | Rewrite a flow with the Integration DSL: inbound AMQP adapter → filter → transformer → router → mail/HTTP outbound | Enterprise Integration Patterns: channel, router, splitter, aggregator |
| 7 | **Redis** | Idempotency-key store (`eventId` with TTL), cache `GET /orders/{id}`, compare Redis pub/sub vs RabbitMQ | Cache vs broker, delivery guarantees |
| 8 | **Batch / file integration** | Spring Batch job: import orders from CSV nightly, chunk processing, skip/retry, restart | Bulk/file-based integration (common in banking) |
| 9 | **Observability** | Correlation ID across HTTP → AMQP → consumer (Micrometer tracing), health/metrics via Actuator | Tracing a request across systems |
| 10 | **Contracts** | OpenAPI for REST, AsyncAPI for events, event versioning (v1 → v2 without breaking consumers) | API and contract governance |

All ten steps are done. Natural next topics, each building on what is here: **consumer-driven contracts** (each consumer
publishes the fields it reads, the producer verifies them; Spring Cloud Contract or Pact JVM, both Apache-2.0),
**security** for the admin endpoints and service-to-service calls (Spring Security, OAuth2 client credentials),
**deployment** (container images with `bootBuildImage`, the liveness/readiness probes from Step 9 in Kubernetes), and
**orchestration** as the alternative to the choreography saga of Step 4.

Suggested extra libraries (all Apache-2.0, compatible with commercial use): Flyway (step 3), WireMock (step 5), Resilience4j (step 5), springdoc-openapi (step 10), Mailpit container for test mail (MIT, step 6).

> Config note: `application.yaml` has not been touched (KOSIGN SEC-001). Connection settings come from Testcontainers `@ServiceConnection`.
> Settings that would normally be properties are done in code instead: retry (`RabbitConfig.listenerErrorHandling`),
> publisher confirms (`OutboxAutoConfiguration`), Hibernate `validate` (`TestcontainersConfiguration`),
> migration folders and default ports (`*ServiceApplication`), payment gateway URL, timeouts, retry and breaker
> (`PaymentGatewayProperties` defaults; override with e.g. `--payment-gateway.read-timeout=5s`), SMTP/SMS settings
> (`NotificationProperties` defaults, e.g. `--notification.smtp-host=...`). notification-service has no application.yaml.
> Step 7: cache TTL, key prefix and Redis timeouts are in `OrderCacheConfiguration` and `RedisTimeouts`; idempotency
> TTLs in `NotificationProperties` (`inProgressTtl` 5 min, `processedTtl` 7 days).
> Step 8: inbox/processed folders, cron, chunk size, skip and retry limits are `OrderImportProperties` defaults
> (e.g. `--order.import.inbox=/data/partner/inbox`, `--order.import.cron=-` to switch the nightly run off); the startup
> job runner is excluded in `OrderServiceApplication` instead of `spring.batch.job.enabled=false`.
> Step 9: observability settings (sampling, RabbitMQ observation, actuator exposure, probes, metric tags) are defaults
> in `ObservabilityDefaults` (an EnvironmentPostProcessor in the shared `observability` module), used only where nothing
> else sets the key. The OTLP endpoint is unset by default (nothing exported); LocalSystem points it at Jaeger.
> Step 10: springdoc runs on its defaults (`/v3/api-docs`, `/swagger-ui.html`); groups are `GroupedOpenApi` beans in
> `OpenApiConfig`; the Swagger UI validator is switched off with a default property in `*ServiceApplication`. The
> contracts are JSON files under `contracts/src/main/resources/contracts/`, not YAML.
> If you move them to application.yaml, keep credentials out of it; use environment variables.
