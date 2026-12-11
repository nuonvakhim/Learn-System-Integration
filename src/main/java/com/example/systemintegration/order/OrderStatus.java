package com.example.systemintegration.order;

public enum OrderStatus {
    CREATED,   // saved by the REST API, event published
    CONFIRMED  // a downstream consumer processed the OrderCreated event
}
