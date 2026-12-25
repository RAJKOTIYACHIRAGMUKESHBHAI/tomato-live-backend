package com.tomatolive.support;

import com.tomatolive.eval.EvalService;
import com.tomatolive.tracking.EtaCalculator;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class SupportTools {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final EtaCalculator etaCalculator;

    public SupportTools(
        JdbcTemplate jdbcTemplate,
        StringRedisTemplate redisTemplate,
        EtaCalculator etaCalculator
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.etaCalculator = etaCalculator;
    }

    public Map<String, Object> getOrderStatus(UUID orderId) {
        var rows = jdbcTemplate.queryForList(
            """
            SELECT o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status, o.total,
                   o.paid_at, o.created_at, o.updated_at,
                   o.delivery_lat, o.delivery_lng,
                   r.name AS restaurant_name, r.lat AS rest_lat, r.lng AS rest_lng
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            WHERE o.id = ?
            """,
            orderId
        );
        if (rows.isEmpty()) {
            return Map.of("found", false, "order_id", orderId.toString());
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", r.get("id").toString());
        out.put("customer_id", r.get("customer_id").toString());
        out.put("restaurant_id", r.get("restaurant_id").toString());
        out.put("restaurant_name", r.get("restaurant_name"));
        out.put("rider_id", r.get("rider_id") != null ? r.get("rider_id").toString() : null);
        out.put("status", r.get("status"));
        out.put("total", r.get("total"));
        out.put("paid", r.get("paid_at") != null);
        out.put("paid_at", r.get("paid_at") != null ? ((Timestamp) r.get("paid_at")).toInstant().toString() : null);
        out.put("created_at", ((Timestamp) r.get("created_at")).toInstant().toString());
        out.put("updated_at", ((Timestamp) r.get("updated_at")).toInstant().toString());
        return out;
    }

    public Map<String, Object> getOrderTimeline(UUID orderId) {
        var events = jdbcTemplate.query(
            """
            SELECT from_status, to_status, created_at
            FROM order_events
            WHERE order_id = ?
            ORDER BY created_at ASC, id ASC
            """,
            (rs, rowNum) -> {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("from_status", rs.getString("from_status"));
                ev.put("to_status", rs.getString("to_status"));
                ev.put("timestamp", rs.getTimestamp("created_at").toInstant().toString());
                return ev;
            },
            orderId
        );
        return Map.of("order_id", orderId.toString(), "event_count", events.size(), "events", events);
    }

    public Map<String, Object> getRiderLocation(UUID orderId) {
        var rows = jdbcTemplate.queryForList(
            """
            SELECT o.status, o.rider_id, o.delivery_lat, o.delivery_lng,
                   r.lat AS rest_lat, r.lng AS rest_lng,
                   rd.name AS rider_name, rd.is_online, rd.lat AS db_lat, rd.lng AS db_lng
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            LEFT JOIN riders rd ON rd.id = o.rider_id
            WHERE o.id = ?
            """,
            orderId
        );
        if (rows.isEmpty()) {
            return Map.of("assigned", false);
        }

        Map<String, Object> row = rows.get(0);
        String status = (String) row.get("status");
        UUID riderId = (UUID) row.get("rider_id");
        double restLat = ((Number) row.get("rest_lat")).doubleValue();
        double restLng = ((Number) row.get("rest_lng")).doubleValue();
        double delLat = row.get("delivery_lat") != null ? ((Number) row.get("delivery_lat")).doubleValue() : restLat + 0.01;
        double delLng = row.get("delivery_lng") != null ? ((Number) row.get("delivery_lng")).doubleValue() : restLng + 0.01;

        if (riderId == null) {
            int eta = etaCalculator.estimateMinutes(status, null, null, restLat, restLng, delLat, delLng);
            Integer onlineRiders = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE is_online = TRUE AND active_order_count < capacity",
                Integer.class
            );
            return Map.of(
                "assigned", false,
                "available_online_riders", onlineRiders != null ? onlineRiders : 0,
                "eta_minutes", eta
            );
        }

        Double lat = row.get("db_lat") != null ? ((Number) row.get("db_lat")).doubleValue() : null;
        Double lng = row.get("db_lng") != null ? ((Number) row.get("db_lng")).doubleValue() : null;
        try {
            var pts = redisTemplate.opsForGeo().position(EvalService.RIDERS_GEO_KEY, riderId.toString());
            if (pts != null && !pts.isEmpty() && pts.get(0) != null) {
                lat = pts.get(0).getY();
                lng = pts.get(0).getX();
            }
        } catch (Exception ignored) {
        }

        Boolean heartbeatAlive = redisTemplate.hasKey("rider:" + riderId + ":seen");
        int eta = etaCalculator.estimateMinutes(status, lat, lng, restLat, restLng, delLat, delLng);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assigned", true);
        out.put("rider_id", riderId.toString());
        out.put("rider_name", row.get("rider_name"));
        out.put("rider_online", Boolean.TRUE.equals(row.get("is_online")) && Boolean.TRUE.equals(heartbeatAlive));
        out.put("lat", lat);
        out.put("lng", lng);
        out.put("eta_minutes", eta);
        return out;
    }

    public Map<String, Object> checkPaymentStatus(UUID orderId) {
        var payments = jdbcTemplate.query(
            "SELECT id, amount, status, created_at FROM payments WHERE order_id = ? ORDER BY created_at DESC",
            (rs, rowNum) -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("payment_id", rs.getObject("id").toString());
                p.put("amount", rs.getBigDecimal("amount"));
                p.put("status", rs.getString("status"));
                p.put("recorded_at", rs.getTimestamp("created_at").toInstant().toString());
                return p;
            },
            orderId
        );
        return Map.of(
            "order_id", orderId.toString(),
            "payment_succeeded", !payments.isEmpty(),
            "payments", payments
        );
    }

    public String classifyDelayReason(Map<String, Object> statusData, Map<String, Object> riderData) {
        String status = (String) statusData.get("status");
        boolean paid = Boolean.TRUE.equals(statusData.get("paid"));
        Instant updatedAt = Instant.parse((String) statusData.get("updated_at"));
        long minsSinceUpdate = Duration.between(updatedAt, Instant.now()).toMinutes();

        if ("DELIVERED".equals(status)) {
            return "DELIVERED";
        }
        if ("CANCELLED".equals(status)) {
            return "CANCELLED";
        }
        if (!paid) {
            return "PAYMENT_PENDING";
        }
        if ("PLACED".equals(status)) {
            return minsSinceUpdate >= 3 ? "RESTAURANT_ACCEPTANCE_DELAY" : "AWAITING_RESTAURANT_ACCEPTANCE";
        }
        if ("ACCEPTED".equals(status)) {
            return minsSinceUpdate >= 10 ? "KITCHEN_PREPARATION_DELAY" : "PREPARING_AT_RESTAURANT";
        }
        if ("READY".equals(status)) {
            boolean assigned = Boolean.TRUE.equals(riderData.get("assigned"));
            if (!assigned) {
                int available = ((Number) riderData.getOrDefault("available_online_riders", 0)).intValue();
                return available == 0 ? "NO_RIDER_AVAILABLE" : "DISPATCHING_TO_NEAREST_RIDER";
            }
            return "RIDER_EN_ROUTE_TO_PICKUP";
        }
        if ("PICKED_UP".equals(status)) {
            return minsSinceUpdate >= 20 ? "TRAFFIC_OR_TRANSIT_DELAY" : "OUT_FOR_DELIVERY";
        }
        return "ON_TRACK";
    }
}