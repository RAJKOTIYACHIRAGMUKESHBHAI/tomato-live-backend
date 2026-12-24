package com.tomatolive.eval;

import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import com.tomatolive.eval.EvalDtos.EvalActorsRequest;
import com.tomatolive.eval.EvalDtos.EvalActorsResponse;
import com.tomatolive.eval.EvalDtos.SeededActor;
import com.tomatolive.eval.EvalDtos.SeededRider;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalService {

    public static final String RIDERS_GEO_KEY = "riders:online";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final JwtService jwtService;

    public EvalService(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate, JwtService jwtService) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.jwtService = jwtService;
    }

    @Transactional
    public EvalActorsResponse seedActors(EvalActorsRequest req) {
        int capacity = (req.riderCapacity() != null && req.riderCapacity() > 0) ? req.riderCapacity() : 2;
        double baseLat = req.near().lat();
        double baseLng = req.near().lng();

        List<SeededRider> seededRiders = new ArrayList<>();
        for (int i = 0; i < req.riders(); i++) {
            UUID id = UUID.randomUUID();
            double lat = baseLat + (i * 0.0003);
            double lng = baseLng + (i * 0.0003);

            jdbcTemplate.update(
                "INSERT INTO riders (id, name, capacity, active_order_count, is_online, lat, lng, last_seen_at) VALUES (?, ?, ?, 0, TRUE, ?, ?, NOW())",
                id, "Eval Rider " + (i + 1), capacity, lat, lng
            );

            // Redis GEO stores (longitude, latitude)
            redisTemplate.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), id.toString());
            redisTemplate.opsForValue().set(
                "rider:" + id + ":seen",
                String.valueOf(Instant.now().getEpochSecond()),
                Duration.ofSeconds(60)
            );

            String token = jwtService.generateToken(id, Role.RIDER);
            seededRiders.add(new SeededRider(id, token, capacity));
        }

        List<SeededActor> seededRestaurants = new ArrayList<>();
        for (int i = 0; i < req.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            double lat = baseLat + (i * 0.0001);
            double lng = baseLng + (i * 0.0001);

            jdbcTemplate.update(
                "INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)",
                id, "Eval Restaurant " + (i + 1), lat, lng
            );

            String token = jwtService.generateToken(id, Role.RESTAURANT);
            seededRestaurants.add(new SeededActor(id, token));
        }

        List<SeededActor> seededCustomers = new ArrayList<>();
        for (int i = 0; i < req.customers(); i++) {
            UUID id = UUID.randomUUID();

            jdbcTemplate.update(
                "INSERT INTO customers (id, name) VALUES (?, ?)",
                id, "Eval Customer " + (i + 1)
            );

            String token = jwtService.generateToken(id, Role.CUSTOMER);
            seededCustomers.add(new SeededActor(id, token));
        }

        return new EvalActorsResponse(seededRiders, seededRestaurants, seededCustomers);
    }
}
