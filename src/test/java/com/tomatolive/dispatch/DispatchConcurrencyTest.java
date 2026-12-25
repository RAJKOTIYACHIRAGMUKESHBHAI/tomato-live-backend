package com.tomatolive.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomatolive.common.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class DispatchConcurrencyTest {

    @Autowired
    private DispatchRepository dispatchRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void onlyOneRiderWinsWhenMultipleRidersAcceptSameOrderConcurrently() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update("INSERT INTO customers (id, name) VALUES (?, ?)", customerId, "Race Customer");
        jdbcTemplate.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)",
            restaurantId, "Race Kitchen", 21.1702, 72.8311);
        jdbcTemplate.update(
            """
            INSERT INTO orders (id, customer_id, restaurant_id, status, total, delivery_lat, delivery_lng, idempotency_key, paid_at)
            VALUES (?, ?, ?, 'ACCEPTED', ?, ?, ?, ?, NOW())
            """,
            orderId, customerId, restaurantId, new BigDecimal("250.00"), 21.1802, 72.8411, "race-key-" + orderId
        );

        int riderCount = 5;
        var riderIds = new ArrayList<UUID>();
        var offerIds = new ArrayList<UUID>();

        for (int i = 0; i < riderCount; i++) {
            UUID rId = UUID.randomUUID();
            UUID oId = UUID.randomUUID();
            riderIds.add(rId);
            offerIds.add(oId);

            jdbcTemplate.update(
                "INSERT INTO riders (id, name, is_online, capacity, active_order_count, lat, lng) VALUES (?, ?, TRUE, 1, 0, ?, ?)",
                rId, "Race Rider " + i, 21.1705, 72.8315
            );
            dispatchRepository.createOffer(oId, orderId, rId, 60);
        }

        jdbcTemplate.update("UPDATE orders SET status = 'READY' WHERE id = ?", orderId);

        CountDownLatch readyLatch = new CountDownLatch(riderCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger conflictCount = new AtomicInteger(0);

        var executor = Executors.newFixedThreadPool(riderCount);
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < riderCount; i++) {
                final UUID rId = riderIds.get(i);
                final UUID ofId = offerIds.get(i);
                tasks.add(() -> {
                    readyLatch.countDown();
                    startLatch.await();
                    try {
                        dispatchRepository.acceptOfferAtomically(rId, ofId);
                        successCount.incrementAndGet();
                    } catch (ApiException ex) {
                        if (ex.getStatus() == HttpStatus.CONFLICT) {
                            conflictCount.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                });
            }

            var futures = new ArrayList<Future<Void>>();
            for (var task : tasks) {
                futures.add(executor.submit(task));
            }

            readyLatch.await();
            startLatch.countDown();

            for (var future : futures) {
                future.get();
            }

            assertEquals(1, successCount.get(), "Exactly one rider must win the order assignment");
            assertEquals(riderCount - 1, conflictCount.get(), "All other concurrent riders must receive 409 Conflict");

            Integer assignmentRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM assignments WHERE order_id = ?", Integer.class, orderId);
            assertEquals(1, assignmentRows);

            Integer totalActiveCount = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(active_order_count), 0) FROM riders WHERE id IN (?, ?, ?, ?, ?)",
                Integer.class, riderIds.toArray()
            );
            assertEquals(1, totalActiveCount, "Losing riders must have active_order_count rolled back to 0");
        } finally {
            executor.shutdownNow();
            jdbcTemplate.update("DELETE FROM assignments WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM offers WHERE order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM orders WHERE id = ?", orderId);
            for (UUID rId : riderIds) {
                jdbcTemplate.update("DELETE FROM riders WHERE id = ?", rId);
            }
            jdbcTemplate.update("DELETE FROM restaurants WHERE id = ?", restaurantId);
            jdbcTemplate.update("DELETE FROM customers WHERE id = ?", customerId);
        }
    }
}