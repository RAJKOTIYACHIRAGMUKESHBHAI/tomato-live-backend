package com.tomatolive.tracking;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.common.ApiException;
import com.tomatolive.eval.EvalService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class TrackingService {

    private record OrderSnapshotRow(
        UUID orderId,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        String status,
        double restaurantLat,
        double restaurantLng,
        double deliveryLat,
        double deliveryLng,
        Double dbRiderLat,
        Double dbRiderLng
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final RedisMessageListenerContainer listenerContainer;
    private final EtaCalculator etaCalculator;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, MessageListener> listenersByOrder = new ConcurrentHashMap<>();

    public TrackingService(
        JdbcTemplate jdbcTemplate,
        StringRedisTemplate redisTemplate,
        RedisMessageListenerContainer listenerContainer,
        EtaCalculator etaCalculator,
        ObjectMapper objectMapper
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.listenerContainer = listenerContainer;
        this.etaCalculator = etaCalculator;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(UUID orderId, AuthPrincipal principal) {
        OrderSnapshotRow row = loadOrderSnapshot(orderId);
        enforceAccess(row, principal);

        SseEmitter emitter = new SseEmitter(0L);
        emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        ensureRedisSubscription(orderId);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            Map<String, Object> initialPayload = buildSnapshotPayload(row);
            emitter.send(SseEmitter.event()
                .name("snapshot")
                .data(objectMapper.writeValueAsString(initialPayload)));
        } catch (IOException ex) {
            removeEmitter(orderId, emitter);
        }

        return emitter;
    }

    private void ensureRedisSubscription(UUID orderId) {
        listenersByOrder.computeIfAbsent(orderId, id -> {
            MessageListener listener = (Message message, byte[] pattern) -> {
                String rawJson = new String(message.getBody(), StandardCharsets.UTF_8);
                broadcastRedisEvent(id, rawJson);
            };
            listenerContainer.addMessageListener(listener, ChannelTopic.of("order:events:" + id));
            return listener;
        });
    }

    private void broadcastRedisEvent(UUID orderId, String rawJson) {
        List<SseEmitter> emitters = emittersByOrder.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        String enrichedJson = rawJson;
        String eventName = "update";
        try {
            Map<String, Object> eventMap = objectMapper.readValue(rawJson, new TypeReference<>() {});
            Object typeObj = eventMap.get("type");
            if (typeObj != null) {
                eventName = typeObj.toString();
            }
            OrderSnapshotRow fresh = loadOrderSnapshot(orderId);
            double[] riderCoords = resolveLiveRiderCoords(fresh);
            int eta = etaCalculator.estimateMinutes(
                fresh.status(),
                riderCoords != null ? riderCoords[0] : null,
                riderCoords != null ? riderCoords[1] : null,
                fresh.restaurantLat(),
                fresh.restaurantLng(),
                fresh.deliveryLat(),
                fresh.deliveryLng()
            );
            eventMap.put("eta_minutes", eta);
            eventMap.putIfAbsent("status", fresh.status());
            enrichedJson = objectMapper.writeValueAsString(eventMap);
        } catch (Exception ignored) {
        }

        for (SseEmitter emitter : new ArrayList<>(emitters)) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(enrichedJson));
            } catch (Exception ex) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId);
                MessageListener listener = listenersByOrder.remove(orderId);
                if (listener != null) {
                    listenerContainer.removeMessageListener(listener, ChannelTopic.of("order:events:" + orderId));
                }
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        emittersByOrder.forEach((orderId, emitters) -> {
            for (SseEmitter emitter : new ArrayList<>(emitters)) {
                try {
                    emitter.send(SseEmitter.event().comment("ping " + Instant.now().getEpochSecond()));
                } catch (Exception ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private Map<String, Object> buildSnapshotPayload(OrderSnapshotRow row) {
        double[] riderCoords = resolveLiveRiderCoords(row);
        Double rLat = riderCoords != null ? riderCoords[0] : null;
        Double rLng = riderCoords != null ? riderCoords[1] : null;

        int eta = etaCalculator.estimateMinutes(
            row.status(), rLat, rLng,
            row.restaurantLat(), row.restaurantLng(),
            row.deliveryLat(), row.deliveryLng()
        );

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "snapshot");
        payload.put("order_id", row.orderId().toString());
        payload.put("status", row.status());
        payload.put("rider_id", row.riderId() != null ? row.riderId().toString() : null);
        if (rLat != null && rLng != null) {
            payload.put("rider_location", Map.of("lat", rLat, "lng", rLng));
        } else {
            payload.put("rider_location", null);
        }
        payload.put("eta_minutes", eta);
        payload.put("updated_at", Instant.now().toString());
        return payload;
    }

    private double[] resolveLiveRiderCoords(OrderSnapshotRow row) {
        if (row.riderId() == null) {
            return null;
        }
        try {
            List<Point> points = redisTemplate.opsForGeo().position(EvalService.RIDERS_GEO_KEY, row.riderId().toString());
            if (points != null && !points.isEmpty() && points.get(0) != null) {
                Point p = points.get(0);
                return new double[]{p.getY(), p.getX()};
            }
        } catch (Exception ignored) {
        }
        if (row.dbRiderLat() != null && row.dbRiderLng() != null) {
            return new double[]{row.dbRiderLat(), row.dbRiderLng()};
        }
        return null;
    }

    private OrderSnapshotRow loadOrderSnapshot(UUID orderId) {
        List<OrderSnapshotRow> rows = jdbcTemplate.query(
            """
            SELECT o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status,
                   o.delivery_lat, o.delivery_lng,
                   r.lat AS rest_lat, r.lng AS rest_lng,
                   rd.lat AS rider_lat, rd.lng AS rider_lng
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            LEFT JOIN riders rd ON rd.id = o.rider_id
            WHERE o.id = ?
            """,
            (rs, rowNum) -> new OrderSnapshotRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                rs.getString("status"),
                rs.getDouble("rest_lat"),
                rs.getDouble("rest_lng"),
                rs.getObject("delivery_lat") != null ? rs.getDouble("delivery_lat") : rs.getDouble("rest_lat") + 0.01,
                rs.getObject("delivery_lng") != null ? rs.getDouble("delivery_lng") : rs.getDouble("rest_lng") + 0.01,
                rs.getObject("rider_lat") != null ? rs.getDouble("rider_lat") : null,
                rs.getObject("rider_lng") != null ? rs.getDouble("rider_lng") : null
            ),
            orderId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        return rows.get(0);
    }

    private void enforceAccess(OrderSnapshotRow row, AuthPrincipal principal) {
        Role role = principal.role();
        if (role == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (role) {
            case CUSTOMER -> row.customerId().equals(principal.actorId());
            case RESTAURANT -> row.restaurantId().equals(principal.actorId());
            case RIDER -> row.riderId() != null && row.riderId().equals(principal.actorId());
            default -> false;
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to track this order");
        }
    }
}
