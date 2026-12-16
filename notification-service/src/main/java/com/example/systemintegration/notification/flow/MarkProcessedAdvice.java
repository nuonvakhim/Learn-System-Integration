package com.example.systemintegration.notification.flow;

import org.springframework.integration.handler.advice.AbstractRequestHandlerAdvice;
import org.springframework.messaging.Message;

/**
 * Step 7: an endpoint advice of our own. Wrapped around the email/SMS sending endpoint, it marks the message DONE
 * in the {@link IdempotencyStore} only when sending succeeded. If sending throws, nothing is marked, and the
 * error flow releases the claim instead.
 */
class MarkProcessedAdvice extends AbstractRequestHandlerAdvice {

    private final IdempotencyStore idempotencyStore;

    MarkProcessedAdvice(IdempotencyStore idempotencyStore) {
        this.idempotencyStore = idempotencyStore;
    }

    @Override
    protected Object doInvoke(ExecutionCallback callback, Object target, Message<?> message) {
        Object result = callback.execute();
        idempotencyStore.complete(NotificationFlows.messageId(message));
        return result;
    }
}
