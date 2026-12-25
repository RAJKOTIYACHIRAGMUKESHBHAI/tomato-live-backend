package com.tomatolive.riders;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

public final class RiderDtos {

    private RiderDtos() {}

    public record LocationPingRequest(
        @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record OfferItem(
        @JsonProperty("offer_id") UUID offerId,
        @JsonProperty("order_id") UUID orderId
    ) {}

    public record RiderOffersResponse(
        List<OfferItem> offers
    ) {}

    public record AcceptOfferResponse(
        @JsonProperty("offer_id") UUID offerId,
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("rider_id") UUID riderId,
        String status
    ) {}
}