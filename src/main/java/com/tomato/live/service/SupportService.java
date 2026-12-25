package com.tomato.live.service;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OrderEventRepository;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.geo.LocationStore;
import com.tomato.live.web.ApiException;
import com.tomato.live.web.Dtos;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Grounded support assistant. It is a small tool-using agent: the question selects
 * a set of read-only tools (find_order, get_order_status, get_rider_location,
 * estimate_eta, diagnose_delay), the tools read the real database/location store,
 * and the answer is built only from their output. If the order does not exist the
 * assistant says so and never invents a status.
 */
@Service
public class SupportService {

    private static final Pattern ORDER_ID = Pattern.compile("ord_[a-z0-9]+", Pattern.CASE_INSENSITIVE);

    private final OrderRepository orderRepository;
    private final OrderEventRepository eventRepository;
    private final RiderRepository riderRepository;
    private final EtaService etaService;
    private final LocationStore locationStore;

    public SupportService(OrderRepository orderRepository, OrderEventRepository eventRepository,
                          RiderRepository riderRepository, EtaService etaService, LocationStore locationStore) {
        this.orderRepository = orderRepository;
        this.eventRepository = eventRepository;
        this.riderRepository = riderRepository;
        this.etaService = etaService;
        this.locationStore = locationStore;
    }

    public Map<String, Object> ask(Dtos.Ask request) {
        String question = request.question() == null ? "" : request.question().trim();
        String lower = question.toLowerCase(Locale.ROOT);
        String orderId = firstNonBlank(request.orderId(), extractOrderId(question));

        List<String> tools = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();

        if (orderId == null) {
            out.put("answer", "Happy to help. Send me the order_id (it looks like ord_ab12cd34ef) "
                    + "and I will read the live order, rider position and ETA for you.");
            out.put("grounded", true);
            out.put("tools_used", List.of());
            return out;
        }

        tools.add("find_order");
        Optional<Order> found = orderRepository.findById(orderId);
        if (found.isEmpty()) {
            out.put("answer", "I could not find an order with id " + orderId
                    + ", so I cannot tell you its status. Please check the id in your confirmation.");
            out.put("order_id", orderId);
            out.put("grounded", false);
            out.put("tools_used", tools);
            return out;
        }

        Order order = found.get();
        tools.add("get_order_status");
        EtaService.Eta eta = etaService.estimate(order);
        List<Map<String, Object>> reasons = diagnose(order);
        boolean late = isLate(order);

        boolean wantsDelay = containsAny(lower, "why", "late", "delay", "slow", "stuck");
        boolean wantsRider = containsAny(lower, "where", "who", "rider", "driver", "track", "location");
        boolean wantsEta = containsAny(lower, "when", "eta", "how long", "arrive", "time");
        boolean wantsDelivered = containsAny(lower, "delivered", "arrived", "done", "finished", "received");

        String riderName = null;
        Double riderDistance = null;
        if (order.getRiderId() != null) {
            tools.add("get_rider_location");
            Rider rider = riderRepository.findById(order.getRiderId()).orElse(null);
            if (rider != null) {
                riderName = rider.getName();
            }
            var position = locationStore.get(order.getRiderId());
            if (position.isPresent()) {
                double targetLat = order.getStatus() == OrderStatus.PICKED_UP ? order.getDropLat() : order.getPickupLat();
                double targetLng = order.getStatus() == OrderStatus.PICKED_UP ? order.getDropLng() : order.getPickupLng();
                riderDistance = Math.round(LocationStore.distanceMeters(
                        position.get().lat(), position.get().lng(), targetLat, targetLng) * 10) / 10.0;
            }
        }
        tools.add("estimate_eta");
        if (wantsDelay || late) {
            tools.add("diagnose_delay");
        }
        tools.add("get_order_timeline");

        out.put("order_id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("total", order.getTotal());
        out.put("eta_minutes", eta.minutes());
        out.put("eta_seconds", eta.seconds());
        out.put("distance_meters", eta.distanceMeters());
        out.put("late", late);
        out.put("delay_reasons", reasons);
        out.put("grounded", true);
        out.put("tools_used", tools);
        out.put("answer", compose(order, eta, late, reasons, riderName, riderDistance,
                wantsDelay, wantsRider, wantsEta, wantsDelivered));
        out.put("timeline", timeline(order.getId()));
        return out;
    }

    public Map<String, Object> classify(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_ORDER_ID", "order_id is required");
        }
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("No order with id " + orderId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("age_minutes", ageMinutes(order.getCreatedAt()));
        out.put("late", isLate(order));
        out.put("delay_reasons", diagnose(order));
        return out;
    }

    /** Ops view: every order that is slower than its SLA bucket, with a classified reason. */
    public Map<String, Object> opsDelays() {
        Instant now = Instant.now();
        List<Map<String, Object>> items = new ArrayList<>();
        collect(items, orderRepository.findOlderThan(List.of(OrderStatus.PLACED), now.minus(Duration.ofMinutes(5)),
                PageRequest.of(0, 200)));
        collect(items, orderRepository.findOlderThan(List.of(OrderStatus.ACCEPTED), now.minus(Duration.ofMinutes(20)),
                PageRequest.of(0, 200)));
        collect(items, orderRepository.findOlderThan(List.of(OrderStatus.READY), now.minus(Duration.ofMinutes(5)),
                PageRequest.of(0, 200)));
        collect(items, orderRepository.findOlderThan(List.of(OrderStatus.PICKED_UP), now.minus(Duration.ofMinutes(35)),
                PageRequest.of(0, 200)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated_at", now);
        out.put("late_orders", items.size());
        out.put("items", items);
        return out;
    }

    private void collect(List<Map<String, Object>> target, List<Order> orders) {
        for (Order order : orders) {
            if (order.getStatus() == OrderStatus.READY && order.getRiderId() != null
                    && order.getReadyAt() != null && order.getReadyAt().isAfter(Instant.now().minus(Duration.ofMinutes(5)))) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("order_id", order.getId());
            item.put("status", order.getStatus().name());
            item.put("age_minutes", ageMinutes(order.getCreatedAt()));
            item.put("rider_id", order.getRiderId());
            item.put("delay_reasons", diagnose(order));
            target.add(item);
        }
    }

    private String compose(Order order, EtaService.Eta eta, boolean late, List<Map<String, Object>> reasons,
                           String riderName, Double riderDistance, boolean wantsDelay, boolean wantsRider,
                           boolean wantsEta, boolean wantsDelivered) {
        if (order.getStatus() == OrderStatus.DELIVERED) {
            return "Yes - order " + order.getId() + " was delivered"
                    + (order.getDeliveredAt() != null ? " at " + order.getDeliveredAt() : "")
                    + (riderName != null ? " by " + riderName : "") + ".";
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            return "Order " + order.getId() + " was cancelled"
                    + (order.getCancelReason() != null ? " (" + order.getCancelReason() + ")" : "")
                    + ", so it will not be delivered.";
        }

        StringBuilder answer = new StringBuilder();
        if (wantsDelay || late) {
            answer.append("Order ").append(order.getId()).append(" is ").append(order.getStatus().name().toLowerCase())
                    .append(" and ").append(late ? "it is running late" : "it is still on time").append(". ");
            Map<String, Object> primary = reasons.get(0);
            answer.append(primary.get("detail")).append(" ");
        } else if (wantsEta) {
            answer.append("Order ").append(order.getId()).append(" is ").append(order.getStatus().name().toLowerCase())
                    .append("; the live ETA is about ").append(eta.minutes()).append(" minute")
                    .append(eta.minutes() == 1 ? "" : "s").append(". ");
        } else if (wantsRider && order.getRiderId() != null) {
            answer.append(riderName == null ? "A rider" : riderName).append(" is handling order ")
                    .append(order.getId()).append(" (").append(order.getStatus().name().toLowerCase()).append("). ");
            if (riderDistance != null) {
                answer.append("They are about ").append(Math.round(riderDistance)).append(" m from ")
                        .append(order.getStatus() == OrderStatus.PICKED_UP ? "you" : "the restaurant")
                        .append(", ETA ").append(eta.minutes()).append(" min. ");
            }
        } else {
            answer.append("Order ").append(order.getId()).append(" is ").append(order.getStatus().name().toLowerCase())
                    .append(". ETA is about ").append(eta.minutes()).append(" minute")
                    .append(eta.minutes() == 1 ? "" : "s").append(". ");
        }

        if (order.getRiderId() != null) {
            answer.append(riderName == null ? "Your rider is assigned" : riderName + " is your rider");
            if (riderDistance != null) {
                answer.append(" and is ").append(Math.round(riderDistance)).append(" m away");
            }
            answer.append(". ");
        } else if (order.getStatus() == OrderStatus.READY) {
            answer.append("We are matching the nearest free rider right now. ");
        } else if (order.getStatus() == OrderStatus.PLACED) {
            answer.append("The restaurant has not accepted the order yet. ");
        }
        if (order.getStatus() != OrderStatus.DELIVERED && order.getStatus() != OrderStatus.CANCELLED) {
            answer.append("Live ETA: ").append(eta.minutes()).append(" min (")
                    .append(Math.round(eta.distanceMeters())).append(" m remaining).");
        }
        return answer.toString().trim();
    }

    /** Pure, explainable classification - every reason is derived from stored state. */
    public List<Map<String, Object>> diagnose(Order order) {
        List<Map<String, Object>> reasons = new ArrayList<>();
        Instant now = Instant.now();
        if (order.getStatus() == OrderStatus.DELIVERED) {
            return List.of(reason("NONE", "The order was delivered, there is no delay.", 1.0));
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            return List.of(reason("ORDER_CANCELLED", "The order was cancelled"
                    + (order.getCancelReason() != null ? " (" + order.getCancelReason() + ")" : "") + ".", 1.0));
        }
        if (order.getPaymentStatus() == com.tomato.live.domain.PaymentStatus.PENDING) {
            reasons.add(reason("PAYMENT_PENDING",
                    "Payment has not been confirmed yet, so the restaurant cannot start the order.", 0.9));
        }
        long age = ageMinutes(order.getCreatedAt());
        switch (order.getStatus()) {
            case PLACED -> {
                if (age > 3) {
                    reasons.add(reason("RESTAURANT_NOT_ACCEPTED",
                            "The restaurant has not accepted the order after " + age + " minutes.", 0.8));
                }
            }
            case ACCEPTED -> {
                if (age > 15) {
                    reasons.add(reason("RESTAURANT_PREPARING_SLOW",
                            "The restaurant is still preparing the food " + age + " minutes after the order.", 0.7));
                }
            }
            case READY -> {
                if (order.getRiderId() == null) {
                    long waiting = order.getReadyAt() == null ? 0 : ageMinutes(order.getReadyAt());
                    reasons.add(reason("NO_RIDER",
                            "The food is ready but no rider has accepted it yet (" + waiting + " min waiting, "
                                    + order.getDispatchAttempts() + " offers sent).", 0.9));
                } else if (!locationStore.isFresh(order.getRiderId(), 120_000)) {
                    reasons.add(reason("RIDER_LOCATION_STALE",
                            "The assigned rider has not sent a location ping for over 2 minutes.", 0.6));
                }
            }
            case PICKED_UP -> {
                EtaService.Eta eta = etaService.estimate(order);
                long sincePickup = order.getPickedUpAt() == null ? 0 : ageMinutes(order.getPickedUpAt());
                if (sincePickup * 60 > eta.seconds() * 1.5) {
                    reasons.add(reason("TRAFFIC_OR_ROUTE",
                            "The rider picked the order up " + sincePickup + " minutes ago but is still "
                                    + Math.round(eta.distanceMeters()) + " m away; likely traffic.", 0.6));
                }
            }
            default -> {
            }
        }
        if (reasons.isEmpty()) {
            reasons.add(reason("NONE", "No delay detected: the order is progressing normally.", 0.8));
        }
        return reasons;
    }

    public boolean isLate(Order order) {
        Instant now = Instant.now();
        return switch (order.getStatus()) {
            case PLACED -> ageMinutes(order.getCreatedAt()) > 5;
            case ACCEPTED -> ageMinutes(order.getCreatedAt()) > 20;
            case READY -> order.getRiderId() == null
                    ? order.getReadyAt() != null && ageMinutes(order.getReadyAt()) > 5
                    : ageMinutes(order.getCreatedAt()) > 30;
            case PICKED_UP -> order.getPickedUpAt() != null && ageMinutes(order.getPickedUpAt()) > 35;
            case DELIVERED, CANCELLED -> false;
        };
    }

    private List<Map<String, Object>> timeline(String orderId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (OrderEvent event : eventRepository.findTop50ByOrderIdOrderByCreatedAtAsc(orderId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", event.getType());
            item.put("at", event.getCreatedAt());
            if (event.getMessage() != null) {
                item.put("message", event.getMessage());
            }
            out.add(item);
        }
        return out;
    }

    private static Map<String, Object> reason(String code, String detail, double confidence) {
        Map<String, Object> reason = new LinkedHashMap<>();
        reason.put("code", code);
        reason.put("detail", detail);
        reason.put("confidence", confidence);
        return reason;
    }

    private static long ageMinutes(Instant instant) {
        return instant == null ? 0 : Math.max(0, Duration.between(instant, Instant.now()).toMinutes());
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String extractOrderId(String question) {
        Matcher matcher = ORDER_ID.matcher(question);
        return matcher.find() ? matcher.group() : null;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return (second != null && !second.isBlank()) ? second.trim() : null;
    }
}
