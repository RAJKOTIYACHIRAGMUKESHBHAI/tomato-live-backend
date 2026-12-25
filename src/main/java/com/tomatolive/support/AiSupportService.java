package com.tomatolive.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.common.ApiException;
import com.tomatolive.support.SupportDtos.SupportAskRequest;
import com.tomatolive.support.SupportDtos.SupportAskResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class AiSupportService {

    private final SupportTools supportTools;
    private final ObjectMapper objectMapper;
    private final String geminiApiKey;
    private final HttpClient httpClient;

    public AiSupportService(
        SupportTools supportTools,
        ObjectMapper objectMapper,
        @Value("${app.gemini-api-key:}") String geminiApiKey
    ) {
        this.supportTools = supportTools;
        this.objectMapper = objectMapper;
        this.geminiApiKey = geminiApiKey;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();
    }

    public SupportAskResponse ask(SupportAskRequest req, AuthPrincipal principal) {
        UUID orderId = req.orderId();

        Map<String, Object> orderStatus = supportTools.getOrderStatus(orderId);
        if (!Boolean.TRUE.equals(orderStatus.get("found"))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }

        enforceOwnership(orderStatus, principal);

        Map<String, Object> timeline = supportTools.getOrderTimeline(orderId);
        Map<String, Object> riderLocation = supportTools.getRiderLocation(orderId);
        Map<String, Object> paymentStatus = supportTools.checkPaymentStatus(orderId);

        List<String> toolsUsed = List.of(
            "get_order_status",
            "get_order_timeline",
            "get_rider_location",
            "check_payment_status"
        );

        String currentStatus = (String) orderStatus.get("status");
        String delayReason = supportTools.classifyDelayReason(orderStatus, riderLocation);
        Integer etaMinutes = riderLocation.get("eta_minutes") instanceof Number n ? n.intValue() : null;

        Map<String, Object> groundedContext = new LinkedHashMap<>();
        groundedContext.put("order_status", orderStatus);
        groundedContext.put("order_timeline", timeline);
        groundedContext.put("rider_location", riderLocation);
        groundedContext.put("payment_status", paymentStatus);
        groundedContext.put("classified_delay_reason", delayReason);

        String answer = tryGenerateWithGemini(req.question(), groundedContext);
        if (answer == null || answer.isBlank()) {
            answer = buildDeterministicAnswer(orderStatus, riderLocation, paymentStatus, delayReason, etaMinutes);
        }

        return new SupportAskResponse(
            orderId,
            answer,
            currentStatus,
            delayReason,
            etaMinutes,
            toolsUsed,
            true
        );
    }

    private String tryGenerateWithGemini(String question, Map<String, Object> groundedContext) {
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return null;
        }
        try {
            String contextJson = objectMapper.writeValueAsString(groundedContext);
            String prompt = """
                You are Tomato Live customer support. Answer strictly using ONLY the verified database/Redis facts below.
                Do NOT invent or guess any numbers, times, rider names, or causes not present in the facts.
                Keep the answer concise (2-3 sentences), clear, and directly helpful.

                Verified Facts:
                %s

                User Question: %s
                """.formatted(contextJson, question);

            Map<String, Object> requestBody = Map.of(
                "contents", List.of(Map.of(
                    "parts", List.of(Map.of("text", prompt))
                )),
                "generationConfig", Map.of("temperature", 0.1, "maxOutputTokens", 220)
            );

            String url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=" + geminiApiKey;
            HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(requestBody)))
                .build();

            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode textNode = root.path("candidates").path(0).path("content").path("parts").path(0).path("text");
                if (!textNode.isMissingNode() && !textNode.asText().isBlank()) {
                    return textNode.asText().trim();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String buildDeterministicAnswer(
        Map<String, Object> orderStatus,
        Map<String, Object> riderLocation,
        Map<String, Object> paymentStatus,
        String delayReason,
        Integer etaMinutes
    ) {
        String status = (String) orderStatus.get("status");
        String restaurant = (String) orderStatus.get("restaurant_name");
        boolean paid = Boolean.TRUE.equals(paymentStatus.get("payment_succeeded"));

        List<String> parts = new ArrayList<>();
        parts.add("Your order from " + restaurant + " is currently in " + status + " status"
            + (paid ? " (payment confirmed)." : " (payment is still pending)."));

        switch (delayReason) {
            case "PAYMENT_PENDING" ->
                parts.add("Processing will begin once payment confirmation is received.");
            case "RESTAURANT_ACCEPTANCE_DELAY", "AWAITING_RESTAURANT_ACCEPTANCE" ->
                parts.add("We are waiting for " + restaurant + " to accept your order.");
            case "KITCHEN_PREPARATION_DELAY", "PREPARING_AT_RESTAURANT" ->
                parts.add("The restaurant is currently preparing your food.");
            case "NO_RIDER_AVAILABLE" ->
                parts.add("Your food is READY, and we are waiting for an online delivery partner with free capacity to become available.");
            case "DISPATCHING_TO_NEAREST_RIDER" ->
                parts.add("Your food is READY and an offer is being dispatched to the nearest available rider.");
            case "RIDER_EN_ROUTE_TO_PICKUP" ->
                parts.add("A rider (" + riderLocation.get("rider_name") + ") is assigned and heading to the restaurant for pickup.");
            case "TRAFFIC_OR_TRANSIT_DELAY", "OUT_FOR_DELIVERY" ->
                parts.add("Your rider (" + riderLocation.get("rider_name") + ") has picked up your order and is on the way to your location.");
            case "DELIVERED" ->
                parts.add("Your order has already been delivered.");
            case "CANCELLED" ->
                parts.add("This order has been cancelled.");
            default -> {
            }
        }

        if (etaMinutes != null && etaMinutes > 0) {
            parts.add("Estimated delivery time is approximately " + etaMinutes + " minutes.");
        }
        return String.join(" ", parts);
    }

    private void enforceOwnership(Map<String, Object> orderStatus, AuthPrincipal principal) {
        Role role = principal.role();
        if (role == Role.ADMIN) {
            return;
        }
        String actorId = principal.actorId().toString();
        boolean allowed = switch (role) {
            case CUSTOMER -> actorId.equals(orderStatus.get("customer_id"));
            case RESTAURANT -> actorId.equals(orderStatus.get("restaurant_id"));
            case RIDER -> actorId.equals(orderStatus.get("rider_id"));
            default -> false;
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to query support for this order");
        }
    }
}
