package com.tomatolive.payments;

import com.fasterxml.jackson.annotation.JsonAlias;
import java.math.BigDecimal;
import java.util.UUID;

public final class WebhookDtos {

    private WebhookDtos() {}

    public record WebhookData(
        @JsonAlias({"order_id", "orderId"}) UUID orderId,
        BigDecimal amount
    ) {}

    public record WebhookPayload(
        @JsonAlias({"id", "event_id", "eventId"}) String id,
        @JsonAlias({"type", "event_type", "eventType"}) String type,
        @JsonAlias({"order_id", "orderId"}) UUID orderId,
        BigDecimal amount,
        WebhookData data
    ) {
        public UUID resolvedOrderId() {
            if (data != null && data.orderId() != null) {
                return data.orderId();
            }
            return orderId;
        }

        public BigDecimal resolvedAmount() {
            if (data != null && data.amount() != null) {
                return data.amount();
            }
            return amount != null ? amount : BigDecimal.ZERO;
        }
    }
}
