package com.tomato.live.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.TomatoProps;
import com.tomato.live.domain.*;
import com.tomato.live.repo.*;
import com.tomato.live.security.AuthPrincipal;
import com.tomato.live.web.ApiException;
import com.tomato.live.web.Dtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Order creation (idempotent), strict state machine and cancellation rules. */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final RiderRepository riderRepository;
    private final OrderEventRepository eventRepository;
    private final OrderViewService viewService;
    private final OfferService offerService;
    private final DispatchService dispatchService;
    private final TrackingService trackingService;
    private final TomatoProps props;
    private final ObjectMapper mapper;

    public OrderService(OrderRepository orderRepository, RestaurantRepository restaurantRepository,
                        CustomerRepository customerRepository, RiderRepository riderRepository,
                        OrderEventRepository eventRepository, OrderViewService viewService,
                        OfferService offerService, DispatchService dispatchService,
                        TrackingService trackingService, TomatoProps props, ObjectMapper mapper) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.riderRepository = riderRepository;
        this.eventRepository = eventRepository;
        this.viewService = viewService;
        this.offerService = offerService;
        this.dispatchService = dispatchService;
        this.trackingService = trackingService;
        this.props = props;
        this.mapper = mapper;
    }

    public record Created(Order order, boolean created) {
    }

    @Transactional
    public Created create(Dtos.CreateOrder request, AuthPrincipal actor, String headerKey) {
        if (!actor.is("customer") && !actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ORDER_REQUIRES_CUSTOMER",
                    "Only a customer (or admin) can place an order");
        }
        String customerId = actor.is("customer") ? actor.id() : firstNonBlank(request.customerId(), actor.id());
        String idempotencyKey = firstNonBlank(headerKey, request.idempotencyKey());
        String requestHash = hash(customerId, request);

        if (idempotencyKey != null) {
            Optional<Order> existing = orderRepository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                Order order = existing.get();
                if (order.getRequestHash() != null && !order.getRequestHash().equals(requestHash)) {
                    throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                            "This Idempotency-Key was already used with a different request body");
                }
                return new Created(order, false);
            }
        }

        Restaurant restaurant = resolveRestaurant(request.restaurantId());
        Customer customer = customerRepository.findById(customerId).orElse(null);

        BigDecimal total = request.total() != null ? request.total() : itemsTotal(request.items());
        if (total == null) {
            total = BigDecimal.ZERO;
        }
        if (total.signum() < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TOTAL", "total must not be negative");
        }

        Order order = new Order();
        order.setId(Ids.order());
        order.setCustomerId(customerId);
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(props.webhookPaymentMode() ? PaymentStatus.PENDING : PaymentStatus.PAID);
        order.setTotal(total.setScale(2, java.math.RoundingMode.HALF_UP));
        order.setPickupLat(restaurant.getLat());
        order.setPickupLng(restaurant.getLng());
        if (request.drop() != null && request.drop().lat() != null && request.drop().lng() != null) {
            order.setDropLat(request.drop().lat());
            order.setDropLng(request.drop().lng());
        } else if (customer != null) {
            order.setDropLat(customer.getLat());
            order.setDropLng(customer.getLng());
        } else {
            order.setDropLat(restaurant.getLat() + 0.02);
            order.setDropLng(restaurant.getLng() + 0.02);
        }
        order.setDropAddress(firstNonBlank(request.address(), "Customer address"));
        order.setItemsJson(itemsJson(request.items()));
        order.setIdempotencyKey(idempotencyKey);
        order.setRequestHash(requestHash);
        order.setSurge(dispatchService.currentSurge());
        orderRepository.saveAndFlush(order);

        eventRepository.save(new OrderEvent(order.getId(), "ORDER_PLACED", actor.role(), actor.id(),
                "Order placed" + (idempotencyKey != null ? " (Idempotency-Key: " + idempotencyKey + ")" : "")));
        if (props.webhookPaymentMode()) {
            eventRepository.save(new OrderEvent(order.getId(), "PAYMENT_PENDING", "system", null,
                    "Waiting for the payment provider webhook"));
        }
        log.info("Order {} created for customer {} (total {})", order.getId(), customerId, order.getTotal());
        return new Created(order, true);
    }

    /**
     * Applies one legal state transition. Order row is locked for the whole
     * transition, so two competing transitions cannot both succeed.
     */
    @Transactional
    public Order transition(String orderId, String targetRaw, AuthPrincipal actor, String reason) {
        OrderStatus target;
        try {
            target = OrderStatus.valueOf(targetRaw == null ? "" : targetRaw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "Unknown status '" + targetRaw + "'. Valid values: PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("No order with id " + orderId));

        if (!order.getStatus().canTransitionTo(target)) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                    "Cannot move an order from " + order.getStatus() + " to " + target,
                    java.util.Map.of("from", order.getStatus().name(), "to", target.name()));
        }
        authorize(order, target, actor);

        if (target == OrderStatus.ACCEPTED && props.webhookPaymentMode()
                && order.getPaymentStatus() != PaymentStatus.PAID) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED",
                    "The restaurant can only accept an order after the payment succeeded");
        }

        Instant now = Instant.now();
        order.setStatus(target);
        order.setUpdatedAt(now);
        switch (target) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> order.setReadyAt(now);
            case PICKED_UP -> order.setPickedUpAt(now);
            case DELIVERED -> order.setDeliveredAt(now);
            case CANCELLED -> {
                order.setCancelReason(firstNonBlank(reason, "Cancelled by " + actor.role()));
                offerService.cancelForOrder(order.getId());
                if (order.getRiderId() != null) {
                    riderRepository.releaseActive(order.getRiderId());
                }
            }
            default -> {
            }
        }
        orderRepository.save(order);

        eventRepository.save(new OrderEvent(order.getId(), "STATUS_" + target.name(), actor.role(), actor.id(),
                reason == null ? "Status changed to " + target.name() : reason));

        if (target == OrderStatus.DELIVERED && order.getRiderId() != null) {
            riderRepository.completeOrder(order.getRiderId());
        }

        Order result = order;
        AfterCommit.run(() -> {
            trackingService.publish(order.getId(), "status", viewService.view(result, true));
            if (target == OrderStatus.READY) {
                dispatchService.enqueue(result.getId(), result.getSurge());
            }
            if (target.isTerminal()) {
                trackingService.close(result.getId());
            }
        });
        return result;
    }

    public Order get(String orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("No order with id " + orderId));
    }

    public Order getForUpdate(String orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("No order with id " + orderId));
    }

    public List<Order> forCustomer(String customerId) {
        return orderRepository.findByCustomerIdOrderByCreatedAtDesc(customerId);
    }

    public List<Order> waitingForRider() {
        return orderRepository.findWaiting(OrderStatus.READY, org.springframework.data.domain.PageRequest.of(0, 100));
    }

    private void authorize(Order order, OrderStatus target, AuthPrincipal actor) {
        if (actor.isAdmin()) {
            return;
        }
        switch (target) {
            case ACCEPTED, READY -> {
                if (!actor.is("restaurant") || !actor.id().equals(order.getRestaurantId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only the restaurant that owns this order can " + target.name().toLowerCase() + " it");
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (!actor.is("rider") || !actor.id().equals(order.getRiderId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only the assigned rider can " + target.name().toLowerCase() + " this order");
                }
            }
            case CANCELLED -> {
                boolean customer = actor.is("customer") && actor.id().equals(order.getCustomerId());
                boolean restaurant = actor.is("restaurant") && actor.id().equals(order.getRestaurantId());
                boolean rider = actor.is("rider") && actor.id().equals(order.getRiderId());
                if (!customer && !restaurant && !rider) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only the customer, the restaurant or the assigned rider can cancel this order");
                }
                if (!order.getStatus().cancellable()) {
                    throw new ApiException(HttpStatus.CONFLICT, "CANNOT_CANCEL",
                            "An order cannot be cancelled once it is " + order.getStatus().name());
                }
            }
            default -> throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Transition not allowed");
        }
    }

    private Restaurant resolveRestaurant(String restaurantId) {
        if (restaurantId != null && !restaurantId.isBlank()) {
            return restaurantRepository.findById(restaurantId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND",
                            "No restaurant with id " + restaurantId));
        }
        return restaurantRepository.findAll().stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "NO_RESTAURANT",
                        "No restaurant exists yet; create actors first"));
    }

    private BigDecimal itemsTotal(List<Dtos.Item> items) {
        if (items == null || items.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (Dtos.Item item : items) {
            BigDecimal price = item.price() == null ? BigDecimal.ZERO : item.price();
            int quantity = item.qty() == null ? 1 : Math.max(0, item.qty());
            total = total.add(price.multiply(BigDecimal.valueOf(quantity)));
        }
        return total;
    }

    private String itemsJson(List<Dtos.Item> items) {
        try {
            return mapper.writeValueAsString(items == null ? List.of() : items);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private String hash(String customerId, Dtos.CreateOrder request) {
        try {
            String body = customerId + "|" + mapper.writeValueAsString(request);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return (second != null && !second.isBlank()) ? second.trim() : null;
    }
}
