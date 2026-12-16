package com.example.systemintegration.notification.flow;

import com.example.systemintegration.notification.CustomerDirectory;
import com.example.systemintegration.notification.CustomerDirectory.Contact;
import com.example.systemintegration.notification.Notification;
import com.example.systemintegration.notification.NotificationProperties;
import com.example.systemintegration.notification.NotificationTemplates;
import com.example.systemintegration.notification.event.OrderEvent;
import com.example.systemintegration.notification.event.OrderEventTranslator;
import com.example.systemintegration.notification.flow.SmsMessages.SmsRequest;
import com.example.systemintegration.notification.flow.SmsMessages.SmsResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.retry.RetryListener;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryState;
import org.springframework.core.retry.Retryable;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.integration.amqp.dsl.Amqp;
import org.springframework.integration.amqp.support.DefaultAmqpHeaderMapper;
import org.springframework.integration.config.EnableIntegrationManagement;
import org.springframework.integration.dsl.IntegrationFlow;
import org.springframework.integration.handler.LoggingHandler;
import org.springframework.integration.handler.advice.RequestHandlerRetryAdvice;
import org.springframework.integration.http.dsl.Http;
import org.springframework.integration.http.support.DefaultHttpHeaderMapper;
import org.springframework.integration.mail.dsl.Mail;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.ErrorMessage;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Properties;

/**
 * Step 6: the notification flow, written with the Spring Integration Java DSL. Each step is one
 * Enterprise Integration Pattern; the comments name them.
 *
 * <pre>
 *  RabbitMQ queue notification-service.order-events
 *    │  (1) Channel Adapter           Amqp.inboundAdapter: AMQP message → Spring Integration Message
 *    ▼
 *  (2) Idempotent Receiver   claim the message id in Redis; taken? ▶ notification.duplicates  (log, drop)
 *    ▼
 *  (3) Message Translator    JSON + routing key → OrderEvent
 *    ▼
 *  (4) Message Filter        not for the customer? ──────────────▶ notification.notForCustomers  (log, drop)
 *    ▼
 *  (5) Content Enricher      + header "contact" (CustomerDirectory: email or SMS, address)
 *    ▼
 *  (6) Message Translator    OrderEvent → Notification (subject, text in customer language)
 *    ▼
 *  (7) Content-Based Router  by contact channel
 *    ├── EMAIL → SimpleMailMessage → Mail.outboundAdapter (SMTP)          ┐ each with a retry advice:
 *    └── SMS   → SmsRequest JSON   → Http.outboundGateway (POST /v1/messages) → log reply ┘ 3 attempts, transient only
 *              (Step 7: the sending endpoints also mark the message id DONE in Redis: MarkProcessedAdvice)
 *
 *  any exception ─▶ error channel notification.errors ─▶ DeadLetterPublisher ─▶ notification-service.dlq
 * </pre>
 *
 * Compare with order-service's {@code @RabbitListener} classes: there, the steps are lines of Java inside one
 * method. Here, they are separate components joined by channels. Each one can be swapped, given its own advice
 * (retry), tapped for logging, and seen in {@code /actuator/integrationgraph}.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
// Step 9: observe (trace + time) our own endpoints, all named "notification.*". The inbound adapter continues the
// trace from the message's traceparent header. "*" would also observe every internal channel: far more spans.
// Declaring this replaces Boot's own @EnableIntegrationManagement (the spring.integration.management.* properties).
@EnableIntegrationManagement(observationPatterns = "notification.*")
public class NotificationFlows {

    public static final String DUPLICATES = "notification.duplicates";
    public static final String NOT_FOR_CUSTOMERS = "notification.notForCustomers";
    public static final String ERRORS = "notification.errors";

    static final String CONTACT_HEADER = "contact";
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    @Bean
    IntegrationFlow orderNotificationFlow(ConnectionFactory connectionFactory,
                                          IdempotencyStore idempotencyStore,
                                          OrderEventTranslator translator,
                                          CustomerDirectory customerDirectory,
                                          NotificationTemplates templates,
                                          NotificationProperties properties,
                                          JavaMailSender mailSender,
                                          RestClient smsGatewayRestClient,
                                          RequestHandlerRetryAdvice transientFailureRetry) {
        // Idempotent Receiver: the outbox (Step 3) delivers at least once and sets message id = eventId, so the same
        // event can arrive twice. Step 7: the ids live in Redis (IdempotencyStore): claimed on arrival, DONE when sent.
        MarkProcessedAdvice markProcessed = new MarkProcessedAdvice(idempotencyStore);

        return IntegrationFlow
                // (1) Channel Adapter: the only part of the flow that knows about RabbitMQ.
                .from(Amqp.inboundAdapter(connectionFactory, RabbitConfig.ORDER_EVENTS_QUEUE)
                        .id("notification.inbound")
                        .headerMapper(inboundHeaderMapper()) // Step 9: let the trace headers in
                        .errorChannel(ERRORS)                                // failures become ErrorMessages
                        .configureContainer(c -> c.defaultRequeueRejected(false)))
                // (2) Idempotent Receiver
                .filter(Message.class, m -> idempotencyStore.claim(messageId(m), redelivered(m)),
                        f -> f.id("notification.dedupe").discardChannel(DUPLICATES))
                // (3) Message Translator: needs the whole message (payload + routing key header)
                .transformWith(t -> t.id("notification.translate")
                        .expectedType(Message.class)
                        .transformer(translator::translate))
                // (4) Message Filter
                .filter(OrderEvent.class, OrderEvent::customerFacing,
                        f -> f.id("notification.customerFacingOnly").discardChannel(NOT_FOR_CUSTOMERS))
                // (5) Content Enricher: the payload stays the same, a header is added
                .enrichHeaders(h -> h.<OrderEvent>headerFunction(CONTACT_HEADER,
                        m -> customerDirectory.lookup(m.getPayload().customerName())))
                // (6) Message Translator: to the canonical model
                .transformWith(t -> t.id("notification.render")
                        .expectedType(Message.class)
                        .<Message<OrderEvent>, Notification>transformer(m ->
                                templates.render(m.getPayload(), m.getHeaders().get(CONTACT_HEADER, Contact.class))))
                // (7) Content-Based Router: one sub-flow per delivery channel
                .route(Notification.class, n -> n.contact().channel().name(), r -> r
                        .id("notification.byChannel")
                        .subFlowMapping(Contact.Channel.EMAIL.name(), email -> email
                                .transform(Notification.class, n -> toMail(n, properties.mailFrom()))
                                .<SimpleMailMessage>log(LoggingHandler.Level.INFO, "notification",
                                        m -> "Emailing '" + m.getPayload().getSubject() + "' to " + firstTo(m.getPayload()))
                                .handle(Mail.outboundAdapter(mailSender),
                                        e -> e.id("notification.sendEmail").advice(markProcessed, transientFailureRetry)))
                        .subFlowMapping(Contact.Channel.SMS.name(), sms -> sms
                                // The SMS API de-duplicates on this key (like Step 5's payment gateway), so a
                                // retry after a timeout can't send the same text twice.
                                .enrichHeaders(h -> h.<Notification>headerFunction(IDEMPOTENCY_KEY,
                                        m -> m.getPayload().eventId()))
                                .transform(Notification.class, n ->
                                        new SmsRequest(n.contact().address(), n.shortText(), "order-" + n.orderId()))
                                .handle(Http.outboundGateway(properties.smsGatewayUrl() + "/v1/messages", smsGatewayRestClient)
                                                .httpMethod(HttpMethod.POST)
                                                // which message headers become HTTP headers: the standard ones + ours
                                                .mappedRequestHeaders(DefaultHttpHeaderMapper.HTTP_REQUEST_HEADER_NAME_PATTERN,
                                                        IDEMPOTENCY_KEY)
                                                .expectedResponseType(SmsResponse.class),
                                        e -> e.id("notification.sendSms").advice(markProcessed, transientFailureRetry))
                                .handle(SmsResponse.class, (response, headers) -> {
                                    log.info("SMS accepted by the gateway: id={} status={}", response.messageId(),
                                            response.status());
                                    return null; // end of the flow
                                })))
                .get();
    }

    @Bean
    IntegrationFlow duplicatesFlow() {
        return IntegrationFlow.from(DUPLICATES)
                .handle(m -> log.info("Duplicate message {} ignored: already processed",
                        m.getHeaders().get(AmqpHeaders.MESSAGE_ID)))
                .get();
    }

    @Bean
    IntegrationFlow notForCustomersFlow(IdempotencyStore idempotencyStore) {
        return IntegrationFlow.from(NOT_FOR_CUSTOMERS)
                .handle(OrderEvent.class, (event, headers) -> {
                    idempotencyStore.complete(headers.get(AmqpHeaders.MESSAGE_ID, String.class)); // handled: by skipping it
                    log.info("{} for order {} is not for the customer, skipped", event.getClass().getSimpleName(),
                            event.orderId());
                    return null;
                })
                .get();
    }

    /** Error channel → DLQ. Errors from ANY step of the main flow land here. */
    @Bean
    IntegrationFlow deadLetterFlow(DeadLetterPublisher deadLetterPublisher) {
        return IntegrationFlow.from(ERRORS)
                .handle(m -> deadLetterPublisher.publish((ErrorMessage) m))
                .get();
    }

    // ---------------------------------------------------------------- infrastructure of the flow

    /**
     * Retry ON THE ENDPOINT that failed, not on the whole message: a redelivery from RabbitMQ would start the flow
     * again at step (2), meet the Idempotent Receiver, and redo every step before the failing one. Only transient failures are
     * retried; with jittered exponential backoff (Step 5).
     */
    @Bean
    RequestHandlerRetryAdvice transientFailureRetry(NotificationProperties properties) {
        RequestHandlerRetryAdvice advice = new RequestHandlerRetryAdvice();
        advice.setRetryPolicy(RetryPolicy.builder()
                .maxRetries(properties.maxAttempts() - 1)             // attempts = 1 + retries
                .delay(properties.retryBackoff())
                .multiplier(2.0)
                .jitter(properties.retryBackoff().dividedBy(2))
                .maxDelay(Duration.ofSeconds(2))
                .predicate(TransientFailures::isTransient)
                .build());
        advice.setRetryListener(new RetryListener() {
            @Override
            public void beforeRetry(RetryPolicy policy, Retryable<?> retryable, RetryState state) {
                log.warn("Transient failure in {}, retrying: {}", retryable.getName(),
                        NestedExceptionUtils.getMostSpecificCause(state.getLastException()).toString());
            }
        });
        return advice;
    }

    /** SMTP client with timeouts (CODE-002). Jakarta Mail's defaults are "wait forever". */
    @Bean
    JavaMailSenderImpl mailSender(NotificationProperties properties) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(properties.smtpHost());
        sender.setPort(properties.smtpPort());
        sender.setDefaultEncoding("UTF-8");
        Properties javaMail = sender.getJavaMailProperties();
        javaMail.put("mail.smtp.connectiontimeout", String.valueOf(properties.connectTimeout().toMillis()));
        javaMail.put("mail.smtp.timeout", String.valueOf(properties.readTimeout().toMillis()));
        javaMail.put("mail.smtp.writetimeout", String.valueOf(properties.readTimeout().toMillis()));
        return sender;
    }

    /**
     * HTTP client for the SMS gateway, with timeouts (CODE-002).
     * <p>
     * Step 9: built from Boot's {@code RestClient.Builder}, NOT {@code RestClient.builder()}. Boot's builder carries the
     * ObservationRegistry: each call gets a client span and a {@code traceparent} header. A builder made by hand has
     * none, and the trace silently stops at the SMS gateway (the same goes for RestTemplate and WebClient).
     */
    @Bean
    RestClient smsGatewayRestClient(RestClient.Builder restClientBuilder, NotificationProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(properties.connectTimeout());
        requestFactory.setReadTimeout(properties.readTimeout());
        return restClientBuilder.requestFactory(requestFactory).build();
    }

    /**
     * Step 9: which AMQP headers become Spring Integration message headers. Since Spring Integration 5.5.23 the
     * inbound default is ONLY the standard AMQP headers: custom ones come from whoever published the message and are
     * not trusted. That silently drops {@code traceparent}, and the flow starts a NEW trace. So we opt in to exactly
     * the W3C trace context headers, nothing more: the adapter's observation then continues the sender's trace.
     */
    static DefaultAmqpHeaderMapper inboundHeaderMapper() {
        DefaultAmqpHeaderMapper mapper = DefaultAmqpHeaderMapper.inboundMapper();
        mapper.setRequestHeaderNames(DefaultAmqpHeaderMapper.STANDARD_REQUEST_HEADER_NAME_PATTERN,
                "traceparent", "tracestate", "baggage");
        return mapper;
    }

    // ---------------------------------------------------------------- helpers

    static String messageId(Message<?> message) {
        String id = message.getHeaders().get(AmqpHeaders.MESSAGE_ID, String.class);
        if (id == null) {
            throw new IllegalArgumentException("Message without a message id: it can't be de-duplicated");
        }
        return id;
    }

    /** RabbitMQ sets this when it delivers a message again because its consumer never acknowledged it. */
    private static boolean redelivered(Message<?> message) {
        return Boolean.TRUE.equals(message.getHeaders().get(AmqpHeaders.REDELIVERED, Boolean.class));
    }

    private static SimpleMailMessage toMail(Notification notification, String from) {
        SimpleMailMessage mail = new SimpleMailMessage();
        mail.setFrom(from);
        mail.setTo(notification.contact().address());
        mail.setSubject(notification.subject());
        mail.setText(notification.text());
        return mail;
    }

    private static String firstTo(SimpleMailMessage mail) {
        String[] to = mail.getTo();
        return to == null || to.length == 0 ? "?" : to[0];
    }
}
