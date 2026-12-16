package com.example.systemintegration.notification;

import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Who to tell, and how. Used by the flow's <b>Content Enricher</b> step: the event only carries a customer name,
 * so the flow looks up the contact details and adds them to the message.
 *
 * <p>A FAKE directory with fixed rules, so the demo needs no customer database:
 * <ul>
 *   <li>a name starting with {@code sms-} prefers SMS, to a phone number derived from the name;</li>
 *   <li>everyone else gets email at {@code <name>@customers.example} (a reserved domain that never delivers).</li>
 * </ul>
 * In a real system this is a call to a customer service or a CRM (an HTTP call needing a timeout, a cache...).
 */
@Component
public class CustomerDirectory {

    public static final String SMS_PREFIX = "sms-";
    public static final String EMAIL_DOMAIN = "customers.example";

    public Contact lookup(String customerName) {
        String name = customerName.trim().toLowerCase(Locale.ROOT);
        if (name.startsWith(SMS_PREFIX)) {
            return new Contact(Contact.Channel.SMS, "+8551" + "%07d".formatted(Math.floorMod(name.hashCode(), 10_000_000)));
        }
        String localPart = name.replaceAll("[^a-z0-9]+", ".").replaceAll("^\\.|\\.$", "");
        return new Contact(Contact.Channel.EMAIL, localPart + "@" + EMAIL_DOMAIN);
    }

    /** Where a notification goes. */
    public record Contact(Channel channel, String address) {

        public enum Channel { EMAIL, SMS }
    }
}
