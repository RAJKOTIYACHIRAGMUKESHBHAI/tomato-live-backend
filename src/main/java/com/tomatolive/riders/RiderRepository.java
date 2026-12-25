package com.tomatolive.riders;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RiderRepository {

    private final JdbcTemplate jdbcTemplate;

    public RiderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean existsById(UUID riderId) {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM riders WHERE id = ?",
            Integer.class,
            riderId
        );
        return count != null && count > 0;
    }

    public void markOnlineIfOffline(UUID riderId, double lat, double lng) {
        jdbcTemplate.update(
            """
            UPDATE riders
            SET is_online = TRUE, lat = ?, lng = ?, last_seen_at = NOW()
            WHERE id = ? AND is_online = FALSE
            """,
            lat, lng, riderId
        );
    }

    public List<UUID> findAllOnlineRiderIds() {
        return jdbcTemplate.queryForList(
            "SELECT id FROM riders WHERE is_online = TRUE",
            UUID.class
        );
    }

    public void markOffline(UUID riderId) {
        jdbcTemplate.update(
            "UPDATE riders SET is_online = FALSE WHERE id = ? AND is_online = TRUE",
            riderId
        );
    }

    public List<UUID> findActiveOrderIdsForRider(UUID riderId) {
        return jdbcTemplate.queryForList(
            """
            SELECT id FROM orders
            WHERE rider_id = ? AND status IN ('ACCEPTED', 'READY', 'PICKED_UP')
            """,
            UUID.class,
            riderId
        );
    }
}