package com.example.systemintegration.notification;

import com.example.systemintegration.notification.CustomerDirectory.Contact;

/**
 * The flow's <b>canonical model</b>: one message for one customer, independent of how it will be delivered.
 * The router then picks the delivery channel; email and SMS each translate it into their own format.
 */
public record Notification(
        String eventId,
        Long orderId,
        String customerName,
        Contact contact,
        String subject,
        String text
) {
    /** SMS is short: greeting plus subject, no body. */
    public String shortText() {
        return "Hi " + customerName + ": " + subject;
    }
}
