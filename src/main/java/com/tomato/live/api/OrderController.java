package com.tomato.live.api;

import com.tomato.live.domain.Order;
import com.tomato.live.security.Auth;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.OrderViewService;
import com.tomato.live.service.TrackingService;
import com.tomato.live.web.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation, state machine and tracking")
public class OrderController {

    private final OrderService orderService;
    private final OrderViewService viewService;
    private final TrackingService trackingService;

    public OrderController(OrderService orderService, OrderViewService viewService, TrackingService trackingService) {
        this.orderService = orderService;
        this.viewService = viewService;
        this.trackingService = trackingService;
    }

    @PostMapping
    @Operation(summary = "Create an order (idempotent with the Idempotency-Key header)")
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody Dtos.CreateOrder request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        OrderService.Created created = orderService.create(request, Auth.principal(), idempotencyKey);
        Map<String, Object> body = viewService.view(created.order());
        return ResponseEntity
                .status(created.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header("Location", "/api/orders/" + created.order().getId())
                .body(body);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Move an order through the state machine (ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED)")
    public Map<String, Object> status(@PathVariable String id, @RequestBody Dtos.StatusChange change) {
        Order order = orderService.transition(id, change.status(), Auth.principal(), change.reason());
        return viewService.view(order, true);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get one order with its rider, ETA and timeline")
    public Map<String, Object> get(@PathVariable String id) {
        return viewService.view(orderService.get(id), true);
    }

    @GetMapping
    @Operation(summary = "List the calling customer's orders")
    public Map<String, Object> list() {
        var principal = Auth.principal();
        Auth.requireAnyRole("customer");
        List<Map<String, Object>> orders = orderService.forCustomer(principal.id()).stream()
                .map(viewService::view)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orders", orders);
        return body;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Server-Sent Events stream: snapshot, status, rider_location and eta events")
    public SseEmitter track(@PathVariable String id) {
        Order order = orderService.get(id);
        return trackingService.subscribe(id, viewService.snapshot(order));
    }
}
