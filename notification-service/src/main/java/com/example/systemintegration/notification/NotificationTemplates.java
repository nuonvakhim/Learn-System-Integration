package com.example.systemintegration.notification;

import com.example.systemintegration.notification.CustomerDirectory.Contact;
import com.example.systemintegration.notification.event.OrderEvent;
import org.springframework.stereotype.Component;

import java.math.RoundingMode;

/**
 * Another <b>Message Translator</b>: a technical event becomes words for a person. Technical reason codes
 * ("OUT_OF_STOCK", "PAYMENT_DECLINED: INSUFFICIENT_FUNDS") never reach the customer as-is.
 */
@Component
public class NotificationTemplates {

    public Notification render(OrderEvent event, Contact contact) {
        String subject;
        String body;
        switch (event) {
            case OrderEvent.Confirmed e -> {
                subject = "Order #%d confirmed".formatted(e.orderId());
                body = """
                        your order #%d (%d x %s, total %s) is confirmed.
                        Payment reference: %s""".formatted(e.orderId(), e.quantity(), e.product(),
                        money(e.amountPaid()), e.paymentId());
            }
            case OrderEvent.Rejected e -> {
                subject = "Order #%d could not be completed".formatted(e.orderId());
                body = "we could not complete your order #%d (%d x %s) because %s."
                        .formatted(e.orderId(), e.quantity(), e.product(), customerFriendly(e.reason()));
            }
            case OrderEvent.Cancelled e -> {
                subject = "Order #%d cancelled".formatted(e.orderId());
                body = "your order #%d has been cancelled as you asked.".formatted(e.orderId());
            }
        }
        String text = "Hi " + event.customerName() + ",\n\n" + body + "\n\nThank you for shopping with us.";
        return new Notification(event.eventId(), event.orderId(), event.customerName(), contact, subject, text);
    }

    /** "51.00 USD". Step 10: the currency comes from the event (v2), or is the v1 default. */
    private static String money(OrderEvent.Money money) {
        return money.amount().setScale(2, RoundingMode.HALF_UP).toPlainString() + " " + money.currency();
    }

    private static String customerFriendly(String reason) {
        if (reason == null) {
            return "of a problem on our side";
        }
        if (reason.startsWith("OUT_OF_STOCK")) {
            return "the product is out of stock";
        }
        if (reason.startsWith("PAYMENT_DECLINED")) {
            return "the payment was declined";
        }
        return "of a problem on our side";
    }
}
