package com.tomatolive.orders;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.orders.OrderDtos.CreateOrderRequest;
import com.tomatolive.orders.OrderDtos.CreateOrderResult;
import com.tomatolive.orders.OrderDtos.OrderResponse;
import com.tomatolive.orders.OrderDtos.UpdateStatusRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderResponse> createOrder(
        @RequestHeader("Idempotency-Key") String idempotencyKey,
        @Valid @RequestBody CreateOrderRequest request,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        CreateOrderResult result = orderService.createOrder(request, idempotencyKey, principal);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.order());
    }

    @GetMapping("/{id}")
    public OrderResponse getOrder(
        @PathVariable UUID id,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return orderService.getOrder(id, principal);
    }

    @PostMapping("/{id}/status")
    public OrderResponse updateStatus(
        @PathVariable UUID id,
        @Valid @RequestBody UpdateStatusRequest request,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return orderService.transitionStatus(id, request.status(), principal);
    }
}
