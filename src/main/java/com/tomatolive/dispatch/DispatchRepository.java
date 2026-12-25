package com.tomatolive.dispatch;

import com.tomatolive.common.ApiException;
import com.tomatolive.riders.RiderDtos.AcceptOfferResponse;
import com.tomatolive.riders.RiderDtos.OfferItem;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DispatchRepository {

    public record OrderTarget(UUID orderId, String status, UUID riderId, double restaurantLat, double restaurantLng) {}

    private final JdbcTemplate jdbcTemplate;

    public DispatchRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<OrderTarget> findOrderTarget(UUID orderId) {
        var rows = jdbcTemplate.query(
            """
            SELECT o.id, o.status, o.rider_id, r.lat AS rest_lat, r.lng AS rest_lng
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            WHERE o.id = ?
            """,
            (rs, rowNum) -> new OrderTarget(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getObject("rider_id", UUID.class),
                rs.getDouble("rest_lat"),
                rs.getDouble("rest_lng")
            ),
            orderId
        );
        return rows.stream().findFirst();
    }

    public boolean hasActiveOfferOrAssignment(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
            """
            SELECT (
                (SELECT COUNT(*) FROM assignments WHERE order_id = ?) +
                (SELECT COUNT(*) FROM offers WHERE order_id = ? AND status = 'PENDING' AND expires_at > NOW())
            )
            """,
            Integer.class,
            orderId, orderId
        );
        return count != null && count > 0;
    }

    public Optional<UUID> pickBestAvailableRider(List<UUID> orderedCandidateIds, UUID orderId) {
        if (orderedCandidateIds.isEmpty()) {
            return Optional.empty();
        }

        List<UUID> eligible = jdbcTemplate.queryForList(
            "SELECT id FROM riders WHERE is_online = TRUE AND active_order_count < capacity",
            UUID.class
        );
        Set<UUID> eligibleSet = new HashSet<>(eligible);

        Set<UUID> previouslyOffered = new HashSet<>(
            jdbcTemplate.queryForList("SELECT rider_id FROM offers WHERE order_id = ?", UUID.class, orderId)
        );

        for (UUID candidate : orderedCandidateIds) {
            if (eligibleSet.contains(candidate) && !previouslyOffered.contains(candidate)) {
                return Optional.of(candidate);
            }
        }

        for (UUID candidate : orderedCandidateIds) {
            if (eligibleSet.contains(candidate)) {
                return Optional.of(candidate);
            }
        }

        return Optional.empty();
    }

    public void createOffer(UUID offerId, UUID orderId, UUID riderId, int timeoutSeconds) {
        Timestamp expiresAt = Timestamp.from(Instant.now().plusSeconds(timeoutSeconds));
        jdbcTemplate.update(
            "INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'PENDING', ?)",
            offerId, orderId, riderId, expiresAt
        );
    }

    public List<OfferItem> findPendingOffersForRider(UUID riderId) {
        return jdbcTemplate.query(
            """
            SELECT id, order_id
            FROM offers
            WHERE rider_id = ? AND status = 'PENDING' AND expires_at > NOW()
            ORDER BY created_at ASC
            """,
            (rs, rowNum) -> new OfferItem(
                rs.getObject("id", UUID.class),
                rs.getObject("order_id", UUID.class)
            ),
            riderId
        );
    }

    @Transactional
    public AcceptOfferResponse acceptOfferAtomically(UUID riderId, UUID offerId) {
        List<UUID> matchedOrderIds = jdbcTemplate.queryForList(
            """
            UPDATE offers
            SET status = 'ACCEPTED'
            WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > NOW()
            RETURNING order_id
            """,
            UUID.class,
            offerId, riderId
        );

        if (matchedOrderIds.isEmpty()) {
            throw diagnoseOfferFailure(riderId, offerId);
        }

        UUID orderId = matchedOrderIds.get(0);

        int assignedRows = jdbcTemplate.update(
            "INSERT INTO assignments (id, order_id, rider_id) VALUES (?, ?, ?) ON CONFLICT (order_id) DO NOTHING",
            UUID.randomUUID(), orderId, riderId
        );
        if (assignedRows == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order was already assigned to another rider");
        }

        int riderRows = jdbcTemplate.update(
            "UPDATE riders SET active_order_count = active_order_count + 1 WHERE id = ? AND active_order_count < capacity",
            riderId
        );
        if (riderRows == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY", "Rider has reached maximum order capacity");
        }

        int orderRows = jdbcTemplate.update(
            "UPDATE orders SET rider_id = ?, updated_at = NOW() WHERE id = ? AND rider_id IS NULL",
            riderId, orderId
        );
        if (orderRows == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order already has a rider");
        }

        jdbcTemplate.update(
            "UPDATE offers SET status = 'EXPIRED' WHERE order_id = ? AND id <> ? AND status = 'PENDING'",
            orderId, offerId
        );

        return new AcceptOfferResponse(offerId, orderId, riderId, "ACCEPTED");
    }

    private ApiException diagnoseOfferFailure(UUID riderId, UUID offerId) {
        var rows = jdbcTemplate.queryForList(
            "SELECT rider_id, status, expires_at FROM offers WHERE id = ?",
            offerId
        );
        if (rows.isEmpty()) {
            return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found");
        }
        Map<String, Object> row = new HashMap<>(rows.get(0));
        UUID ownerId = (UUID) row.get("rider_id");
        if (!ownerId.equals(riderId)) {
            return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer belongs to another rider");
        }
        String status = (String) row.get("status");
        Timestamp expiresAt = (Timestamp) row.get("expires_at");
        if ("EXPIRED".equals(status) || (expiresAt != null && !expiresAt.toInstant().isAfter(Instant.now()))) {
            return new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired");
        }
        return new ApiException(HttpStatus.CONFLICT, "OFFER_UNAVAILABLE", "Offer is no longer pending");
    }

    public List<UUID> expireTimedOutOffers() {
        return jdbcTemplate.queryForList(
            """
            UPDATE offers
            SET status = 'EXPIRED'
            WHERE status = 'PENDING' AND expires_at <= NOW()
            RETURNING order_id
            """,
            UUID.class
        );
    }

    public List<UUID> findUnassignedReadyOrdersWithoutOffer() {
        return jdbcTemplate.queryForList(
            """
            SELECT o.id
            FROM orders o
            WHERE o.status = 'READY'
              AND o.rider_id IS NULL
              AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.order_id = o.id)
              AND NOT EXISTS (
                  SELECT 1 FROM offers f
                  WHERE f.order_id = o.id AND f.status = 'PENDING' AND f.expires_at > NOW()
              )
            """,
            UUID.class
        );
    }
}