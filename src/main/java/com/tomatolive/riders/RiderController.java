package com.tomatolive.riders;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.dispatch.DispatchService;
import com.tomatolive.riders.RiderDtos.AcceptOfferResponse;
import com.tomatolive.riders.RiderDtos.LocationPingRequest;
import com.tomatolive.riders.RiderDtos.RiderOffersResponse;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderLocationService locationService;
    private final DispatchService dispatchService;

    public RiderController(RiderLocationService locationService, DispatchService dispatchService) {
        this.locationService = locationService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    public Map<String, Object> updateLocation(
        @PathVariable UUID id,
        @Valid @RequestBody LocationPingRequest request,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return locationService.recordPing(id, request, principal);
    }

    @GetMapping("/{id}/offers")
    public RiderOffersResponse getOffers(
        @PathVariable UUID id,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return dispatchService.getPendingOffers(id, principal);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public AcceptOfferResponse acceptOffer(
        @PathVariable UUID id,
        @PathVariable UUID offerId,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return dispatchService.acceptOffer(id, offerId, principal);
    }
}