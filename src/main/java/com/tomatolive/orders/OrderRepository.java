package com.tomatolive.orders;

import com.tomatolive.orders.OrderDtos.OrderResponse;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRepository {

    private final JdbcTemplate jdbcTemplate;

    public OrderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insertOrderIfAbsent(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        String status,
        BigDecimal total,
        double deliveryLat,
        double deliveryLng,
        String idempotencyKey
    ) {
        int rows = jdbcTemplate.update(
            """
            INSERT INTO orders (id, customer_id, restaurant_id, status, total, delivery_lat, delivery_lng, idempotency_key)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """,
            id, customerId, restaurantId, status, total, deliveryLat, deliveryLng, idempotencyKey
        );
        return rows > 0;
    }

    public Optional<OrderResponse> findById(UUID id) {
        List<OrderResponse> rows = jdbcTemplate.query(
            "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid_at, created_at FROM orders WHERE id = ?",
            this::mapRow,
            id
        );
        return rows.stream().findFirst();
    }

    public Optional<OrderResponse> findByIdempotencyKey(String idempotencyKey) {
        List<OrderResponse> rows = jdbcTemplate.query(
            "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid_at, created_at FROM orders WHERE idempotency_key = ?",
            this::mapRow,
            idempotencyKey
        );
        return rows.stream().findFirst();
    }

    public Optional<double[]> findRestaurantCoords(UUID restaurantId) {
        List<double[]> rows = jdbcTemplate.query(
            "SELECT lat, lng FROM restaurants WHERE id = ?",
            (rs, rowNum) -> new double[]{rs.getDouble("lat"), rs.getDouble("lng")},
            restaurantId
        );
        return rows.stream().findFirst();
    }

    public int updateStatusOptimistic(UUID orderId, String expectedStatus, String nextStatus) {
        return jdbcTemplate.update(
            "UPDATE orders SET status = ?, updated_at = NOW() WHERE id = ? AND status = ?",
            nextStatus, orderId, expectedStatus
        );
    }

    public void insertEvent(UUID orderId, String fromStatus, String toStatus, UUID actorId) {
        jdbcTemplate.update(
            "INSERT INTO order_events (order_id, from_status, to_status, actor_id) VALUES (?, ?, ?, ?)",
            orderId, fromStatus, toStatus, actorId
        );
    }

    public void decrementRiderActiveOrders(UUID riderId) {
        jdbcTemplate.update(
            "UPDATE riders SET active_order_count = GREATEST(active_order_count - 1, 0) WHERE id = ?",
            riderId
        );
    }

    private OrderResponse mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp paidTs = rs.getTimestamp("paid_at");
        Instant paidAt = paidTs != null ? paidTs.toInstant() : null;
        Instant createdAt = rs.getTimestamp("created_at").toInstant();
        return new OrderResponse(
            rs.getObject("id", UUID.class),
            rs.getObject("customer_id", UUID.class),
            rs.getObject("restaurant_id", UUID.class),
            rs.getObject("rider_id", UUID.class),
            rs.getString("status"),
            rs.getBigDecimal("total"),
            paidAt,
            createdAt
        );
    }
}
