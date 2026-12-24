package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record OrderItemInput(
        String name,
        Integer qty,
        @JsonAlias({"price", "unit_price", "unitPrice"}) BigDecimal price
    ) {}

    public record CreateOrderRequest(
        @JsonAlias({"restaurant_id", "restaurantId"}) @NotNull UUID restaurantId,
        @JsonAlias({"customer_id", "customerId"}) UUID customerId,
        BigDecimal total,
        List<OrderItemInput> items,
        @JsonAlias({"delivery_lat", "deliveryLat"}) Double deliveryLat,
        @JsonAlias({"delivery_lng", "deliveryLng"}) Double deliveryLng
    ) {}

    public record UpdateStatusRequest(
        @NotBlank String status
    ) {}

    public record OrderResponse(
        UUID id,
        @JsonProperty("customer_id") UUID customerId,
        @JsonProperty("restaurant_id") UUID restaurantId,
        @JsonProperty("rider_id") UUID riderId,
        String status,
        BigDecimal total,
        @JsonProperty("paid_at") Instant paidAt,
        @JsonProperty("created_at") Instant createdAt
    ) {}

    public record CreateOrderResult(OrderResponse order, boolean created) {}
}
