package com.tomatolive.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.common.ApiException;
import com.tomatolive.orders.OrderDtos.CreateOrderRequest;
import com.tomatolive.orders.OrderDtos.CreateOrderResult;
import com.tomatolive.orders.OrderDtos.OrderItemInput;
import com.tomatolive.orders.OrderDtos.OrderResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    public static final String DISPATCH_QUEUE_KEY = "dispatch:queue";

    private final OrderRepository orderRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public OrderService(OrderRepository orderRepository, StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public CreateOrderResult createOrder(CreateOrderRequest req, String idempotencyKey, AuthPrincipal principal) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_HEADER", "Idempotency-Key header is required");
        }

        UUID customerId = resolveCustomerId(req, principal);
        BigDecimal resolvedTotal = resolveTotal(req);

        double[] restaurantCoords = orderRepository.findRestaurantCoords(req.restaurantId())
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

        double deliveryLat = req.deliveryLat() != null ? req.deliveryLat() : restaurantCoords[0] + 0.01;
        double deliveryLng = req.deliveryLng() != null ? req.deliveryLng() : restaurantCoords[1] + 0.01;

        UUID newOrderId = UUID.randomUUID();
        boolean inserted = orderRepository.insertOrderIfAbsent(
            newOrderId,
            customerId,
            req.restaurantId(),
            OrderStatus.PLACED.name(),
            resolvedTotal,
            deliveryLat,
            deliveryLng,
            idempotencyKey.trim()
        );

        if (inserted) {
            orderRepository.insertEvent(newOrderId, null, OrderStatus.PLACED.name(), principal.actorId());
            OrderResponse createdOrder = orderRepository.findById(newOrderId).orElseThrow();
            return new CreateOrderResult(createdOrder, true);
        }

        OrderResponse existingOrder = orderRepository.findByIdempotencyKey(idempotencyKey.trim())
            .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Duplicate idempotency key"));
        return new CreateOrderResult(existingOrder, false);
    }

    public OrderResponse getOrder(UUID orderId, AuthPrincipal principal) {
        OrderResponse order = orderRepository.findById(orderId)
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (principal.role() == Role.CUSTOMER && !order.customerId().equals(principal.actorId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view another customer's order");
        }
        return order;
    }

    @Transactional
    public OrderResponse transitionStatus(UUID orderId, String rawNextStatus, AuthPrincipal principal) {
        OrderStatus nextStatus;
        try {
            nextStatus = OrderStatus.valueOf(rawNextStatus.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS", "Unknown order status: " + rawNextStatus);
        }

        OrderResponse current = orderRepository.findById(orderId)
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        OrderStatus currentStatus = OrderStatus.valueOf(current.status());
        if (!currentStatus.canTransitionTo(nextStatus)) {
            throw new ApiException(
                HttpStatus.CONFLICT,
                "INVALID_TRANSITION",
                "Cannot transition order from " + currentStatus + " to " + nextStatus
            );
        }

        if (currentStatus == OrderStatus.PLACED
            && nextStatus == OrderStatus.ACCEPTED
            && current.paidAt() == null) {
            throw new ApiException(
                HttpStatus.CONFLICT,
                "PAYMENT_REQUIRED",
                "Order cannot be accepted before payment succeeds"
            );
        }

        enforceTransitionRole(current, nextStatus, principal);

        int updated = orderRepository.updateStatusOptimistic(orderId, currentStatus.name(), nextStatus.name());
        if (updated == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION", "Order state changed concurrently");
        }

        orderRepository.insertEvent(orderId, currentStatus.name(), nextStatus.name(), principal.actorId());

        if (nextStatus == OrderStatus.READY) {
            redisTemplate.opsForList().leftPush(DISPATCH_QUEUE_KEY, orderId.toString());
        } else if (nextStatus == OrderStatus.DELIVERED && current.riderId() != null) {
            orderRepository.decrementRiderActiveOrders(current.riderId());
        }

        publishStatusEvent(orderId, nextStatus.name());
        return orderRepository.findById(orderId).orElseThrow();
    }

    public void publishStatusEvent(UUID orderId, String status) {
        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                "type", "status",
                "order_id", orderId.toString(),
                "status", status,
                "updated_at", Instant.now().toString()
            ));
            redisTemplate.convertAndSend("order:events:" + orderId, payload);
        } catch (Exception ignored) {
        }
    }

    private BigDecimal resolveTotal(CreateOrderRequest req) {
        BigDecimal total = req.total();
        if (total == null && req.items() != null && !req.items().isEmpty()) {
            BigDecimal sum = BigDecimal.ZERO;
            for (OrderItemInput item : req.items()) {
                if (item.price() != null) {
                    int qty = (item.qty() != null && item.qty() > 0) ? item.qty() : 1;
                    sum = sum.add(item.price().multiply(BigDecimal.valueOf(qty)));
                }
            }
            total = sum;
        }
        if (total == null || total.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Order total must be greater than 0");
        }
        return total;
    }

    private UUID resolveCustomerId(CreateOrderRequest req, AuthPrincipal principal) {
        if (principal.role() == Role.CUSTOMER) {
            return principal.actorId();
        }
        if (principal.role() == Role.ADMIN && req.customerId() != null) {
            return req.customerId();
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers can place orders");
    }

    private void enforceTransitionRole(OrderResponse order, OrderStatus nextStatus, AuthPrincipal principal) {
        Role role = principal.role();
        if (role == Role.ADMIN) {
            return;
        }
        switch (nextStatus) {
            case ACCEPTED, READY -> {
                if (role != Role.RESTAURANT || !order.restaurantId().equals(principal.actorId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the assigned restaurant can update this status");
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (role != Role.RIDER || order.riderId() == null || !order.riderId().equals(principal.actorId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the assigned rider can update this status");
                }
            }
            case CANCELLED -> {
                boolean isOrderCustomer = role == Role.CUSTOMER && order.customerId().equals(principal.actorId());
                boolean isOrderRestaurant = role == Role.RESTAURANT && order.restaurantId().equals(principal.actorId());
                if (!isOrderCustomer && !isOrderRestaurant) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to cancel this order");
                }
            }
            default -> throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION", "Illegal transition");
        }
    }
}
