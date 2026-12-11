# System Integration — Learning Guide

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
4. Read the `NOTE` in `OrderService.create` about the **dual-write problem**.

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

Suggested extra libraries (all Apache-2.0, compatible with commercial use): Flyway (step 3), WireMock (step 5), Resilience4j (step 5), springdoc-openapi (step 10), Mailpit container for test mail (MIT, step 6).

> Config note: `application.yaml` has not been touched (KOSIGN SEC-001). Connection settings come from Testcontainers `@ServiceConnection`.
> Later steps (e.g. retry tuning) may need properties there. Keep credentials out of it; use environment variables.
