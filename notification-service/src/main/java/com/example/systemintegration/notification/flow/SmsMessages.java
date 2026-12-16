package com.example.systemintegration.notification.flow;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The SMS gateway's HTTP contract (an outside API, so we only model what we use). */
final class SmsMessages {

    private SmsMessages() {
    }

    /** POST /v1/messages */
    record SmsRequest(String to, String text, String reference) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SmsResponse(String messageId, String status) {
    }
}
