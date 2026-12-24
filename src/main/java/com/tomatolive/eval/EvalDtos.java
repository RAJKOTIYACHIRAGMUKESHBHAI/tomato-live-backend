package com.tomatolive.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

public final class EvalDtos {

    private EvalDtos() {}

    public record GeoPoint(double lat, double lng) {}

    public record EvalActorsRequest(
        @Min(0) int riders,
        @Min(0) int restaurants,
        @Min(0) int customers,
        @NotNull @Valid GeoPoint near,
        @JsonProperty("rider_capacity") Integer riderCapacity
    ) {}

    public record SeededRider(UUID id, String token, int capacity) {}

    public record SeededActor(UUID id, String token) {}

    public record EvalActorsResponse(
        List<SeededRider> riders,
        List<SeededActor> restaurants,
        List<SeededActor> customers
    ) {}
}
