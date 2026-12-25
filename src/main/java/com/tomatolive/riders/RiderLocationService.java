package com.tomatolive.riders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.common.ApiException;
import com.tomatolive.eval.EvalService;
import com.tomatolive.riders.RiderDtos.LocationPingRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RiderLocationService {

    private final RiderRepository riderRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RiderLocationService(
        RiderRepository riderRepository,
        StringRedisTemplate redisTemplate,
        ObjectMapper objectMapper
    ) {
        this.riderRepository = riderRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> recordPing(UUID riderId, LocationPingRequest req, AuthPrincipal principal) {
        if (principal.role() != Role.ADMIN && (principal.role() != Role.RIDER || !principal.actorId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update another rider's location");
        }

        if (!riderRepository.existsById(riderId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }

        redisTemplate.opsForGeo().add(EvalService.RIDERS_GEO_KEY, new Point(req.lng(), req.lat()), riderId.toString());
        redisTemplate.opsForValue().set(
            "rider:" + riderId + ":seen",
            String.valueOf(Instant.now().getEpochSecond()),
            Duration.ofSeconds(60)
        );

        riderRepository.markOnlineIfOffline(riderId, req.lat(), req.lng());

        List<UUID> activeOrderIds = riderRepository.findActiveOrderIdsForRider(riderId);
        for (UUID orderId : activeOrderIds) {
            publishLocationEvent(orderId, riderId, req.lat(), req.lng());
        }

        return Map.of("status", "ok", "rider_id", riderId.toString());
    }

    @Scheduled(fixedDelay = 10000)
    public void sweepSilentRiders() {
        List<UUID> onlineIds = riderRepository.findAllOnlineRiderIds();
        for (UUID riderId : onlineIds) {
            Boolean alive = redisTemplate.hasKey("rider:" + riderId + ":seen");
            if (alive == null || !alive) {
                riderRepository.markOffline(riderId);
                redisTemplate.opsForGeo().remove(EvalService.RIDERS_GEO_KEY, riderId.toString());
            }
        }
    }

    private void publishLocationEvent(UUID orderId, UUID riderId, double lat, double lng) {
        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                "type", "rider_location",
                "order_id", orderId.toString(),
                "rider_id", riderId.toString(),
                "lat", lat,
                "lng", lng,
                "updated_at", Instant.now().toString()
            ));
            redisTemplate.convertAndSend("order:events:" + orderId, payload);
        } catch (Exception ignored) {
        }
    }
}