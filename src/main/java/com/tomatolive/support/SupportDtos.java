package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {}

    public record SupportAskRequest(
        @JsonAlias({"order_id", "orderId"}) @NotNull UUID orderId,
        @JsonAlias({"question", "message", "query"}) @NotBlank String question
    ) {}

    public record SupportAskResponse(
        @JsonProperty("order_id") UUID orderId,
        String answer,
        @JsonProperty("order_status") String orderStatus,
        @JsonProperty("delay_reason") String delayReason,
        @JsonProperty("eta_minutes") Integer etaMinutes,
        @JsonProperty("tools_used") List<String> toolsUsed,
        boolean grounded
    ) {}
}
