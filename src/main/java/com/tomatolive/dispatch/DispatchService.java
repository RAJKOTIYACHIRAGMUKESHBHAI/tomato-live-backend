package com.tomatolive.dispatch;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.common.ApiException;
import com.tomatolive.dispatch.DispatchRepository.OrderTarget;
import com.tomatolive.eval.EvalService;
import com.tomatolive.riders.RiderDtos.AcceptOfferResponse;
import com.tomatolive.riders.RiderDtos.RiderOffersResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class DispatchService {

    private static final int OFFER_TIMEOUT_SECONDS = 30;
    private static final double SEARCH_RADIUS_KM = 25.0;

    private final DispatchRepository dispatchRepository;
    private final StringRedisTemplate redisTemplate;

    public DispatchService(DispatchRepository dispatchRepository, StringRedisTemplate redisTemplate) {
        this.dispatchRepository = dispatchRepository;
        this.redisTemplate = redisTemplate;
    }

    public RiderOffersResponse getPendingOffers(UUID riderId, AuthPrincipal principal) {
        if (principal.role() != Role.ADMIN && (principal.role() != Role.RIDER || !principal.actorId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view another rider's offers");
        }
        return new RiderOffersResponse(dispatchRepository.findPendingOffersForRider(riderId));
    }

    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId, AuthPrincipal principal) {
        if (principal.role() != Role.ADMIN && (principal.role() != Role.RIDER || !principal.actorId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot accept offer for another rider");
        }
        return dispatchRepository.acceptOfferAtomically(riderId, offerId);
    }

    public void dispatchOrder(UUID orderId) {
        Optional<OrderTarget> targetOpt = dispatchRepository.findOrderTarget(orderId);
        if (targetOpt.isEmpty()) {
            return;
        }
        OrderTarget target = targetOpt.get();
        if (!"READY".equals(target.status()) || target.riderId() != null) {
            return;
        }
        if (dispatchRepository.hasActiveOfferOrAssignment(orderId)) {
            return;
        }

        List<UUID> nearbyRiders = findNearestRidersFromGeo(target.restaurantLng(), target.restaurantLat());
        Optional<UUID> chosenRider = dispatchRepository.pickBestAvailableRider(nearbyRiders, orderId);

        chosenRider.ifPresent(riderId ->
            dispatchRepository.createOffer(UUID.randomUUID(), orderId, riderId, OFFER_TIMEOUT_SECONDS)
        );
    }

    private List<UUID> findNearestRidersFromGeo(double lng, double lat) {
        Circle area = new Circle(new Point(lng, lat), new Distance(SEARCH_RADIUS_KM, Metrics.KILOMETERS));
        var args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().sortAscending();
        var results = redisTemplate.opsForGeo().radius(EvalService.RIDERS_GEO_KEY, area, args);

        List<UUID> candidateIds = new ArrayList<>();
        if (results != null) {
            for (var r : results) {
                try {
                    candidateIds.add(UUID.fromString(r.getContent().getName()));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return candidateIds;
    }
}