package com.tomatolive.payments;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.UUID;

public final class WebhookDtos {

    private WebhookDtos() {}

    public record WebhookData(
        @JsonProperty("order_id") UUID orderId,
        BigDecimal amount
    ) {}

    public record WebhookPayload(
        String id,
        String type,
        WebhookData data
    ) {}
}
