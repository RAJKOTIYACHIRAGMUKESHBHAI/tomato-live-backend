package com.tomatolive.payments;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.common.ApiException;
import com.tomatolive.orders.OrderService;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.payments.WebhookDtos.WebhookPayload;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentWebhookService {

    private static final long MAX_REPLAY_AGE_SECONDS = 300; // 5 minutes

    private final String webhookSecret;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final OrderService orderService;

    public PaymentWebhookService(
        @Value("${app.webhook-secret}") String webhookSecret,
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        OrderService orderService
    ) {
        this.webhookSecret = webhookSecret;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.orderService = orderService;
    }

    @Transactional
    public Map<String, Object> handleWebhook(String signatureHeader, String rawBody) {
        verifySignatureAndTimestamp(signatureHeader, rawBody);

        WebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, WebhookPayload.class);
        } catch (Exception ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Malformed webhook JSON");
        }

        if (payload.id() == null || payload.id().isBlank() || payload.data() == null || payload.data().orderId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Missing id or data.order_id");
        }

        // Idempotent event deduplication
        int insertedEvent = jdbcTemplate.update(
            "INSERT INTO webhook_events (provider_event_id) VALUES (?) ON CONFLICT (provider_event_id) DO NOTHING",
            payload.id()
        );
        if (insertedEvent == 0) {
            return Map.of("status", "already_processed", "event_id", payload.id());
        }

        if ("payment.succeeded".equals(payload.type())) {
            UUID orderId = payload.data().orderId();
            BigDecimal amount = payload.data().amount() != null ? payload.data().amount() : BigDecimal.ZERO;

            jdbcTemplate.update(
                "INSERT INTO payments (id, order_id, amount, status) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), orderId, amount, "SUCCEEDED"
            );

            int accepted = jdbcTemplate.update(
                """
                UPDATE orders
                SET paid_at = COALESCE(paid_at, NOW()),
                    status = CASE WHEN status = 'PLACED' THEN 'ACCEPTED' ELSE status END,
                    updated_at = NOW()
                WHERE id = ?
                """,
                orderId
            );

            if (accepted > 0) {
                jdbcTemplate.update(
                    "INSERT INTO order_events (order_id, from_status, to_status, actor_id) VALUES (?, ?, ?, NULL)",
                    orderId, OrderStatus.PLACED.name(), OrderStatus.ACCEPTED.name()
                );
                orderService.publishStatusEvent(orderId, OrderStatus.ACCEPTED.name());
            }
        }

        return Map.of("status", "processed", "event_id", payload.id());
    }

    private void verifySignatureAndTimestamp(String signatureHeader, String rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank() || rawBody == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Missing X-Signature header");
        }

        Long timestamp = null;
        String v1Signature = null;

        for (String part : signatureHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2) {
                if ("t".equals(kv[0])) {
                    try {
                        timestamp = Long.parseLong(kv[1]);
                    } catch (NumberFormatException ignored) {
                    }
                } else if ("v1".equals(kv[0])) {
                    v1Signature = kv[1];
                }
            }
        }

        if (timestamp == null || v1Signature == null || v1Signature.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature header");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - timestamp) > MAX_REPLAY_AGE_SECONDS) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "WEBHOOK_REPLAY_REJECTED", "Webhook timestamp outside allowed window");
        }

        String signedPayload = timestamp + "." + rawBody;
        String expectedHex = computeHmacSha256Hex(webhookSecret, signedPayload);

        boolean valid = MessageDigest.isEqual(
            expectedHex.getBytes(StandardCharsets.UTF_8),
            v1Signature.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        if (!valid) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    private String computeHmacSha256Hex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] rawHmac = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(rawHmac);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }
}
