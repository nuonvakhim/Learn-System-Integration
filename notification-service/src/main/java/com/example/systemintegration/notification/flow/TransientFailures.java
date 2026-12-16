package com.example.systemintegration.notification.flow;

import org.springframework.mail.MailSendException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * Which failures are worth retrying (same rule as Step 5): the other side is temporarily unable to answer.
 * Spring Integration wraps exceptions (MessageHandlingException ...), so we look through the whole cause chain.
 */
final class TransientFailures {

    private TransientFailures() {
    }

    static boolean isTransient(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof HttpServerErrorException                  // 5xx
                    || t instanceof HttpClientErrorException.TooManyRequests // 429
                    || t instanceof ResourceAccessException             // connect/read timeout, connection refused
                    || t instanceof MailSendException) {                // SMTP server unreachable or refused (*)
                return true;
            }
            if (t instanceof HttpClientErrorException) {                // other 4xx: our request is wrong
                return false;
            }
        }
        return false;
    }
    // (*) Simplified: a MailSendException can also mean "no such mailbox" (permanent). A real system would look at
    //     the SMTP reply code: 4xx = try again later, 5xx = give up.
}
