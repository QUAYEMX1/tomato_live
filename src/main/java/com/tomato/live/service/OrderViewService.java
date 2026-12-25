package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OrderEventRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.geo.LocationStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Turns entities into the JSON contract (snake_case, as documented in the brief). */
@Service
public class OrderViewService {

    private final ObjectMapper mapper;
    private final EtaService etaService;
    private final LocationStore locationStore;
    private final RiderRepository riderRepository;
    private final OrderEventRepository orderEventRepository;

    public OrderViewService(ObjectMapper mapper, EtaService etaService, LocationStore locationStore,
                            RiderRepository riderRepository, OrderEventRepository orderEventRepository) {
        this.mapper = mapper;
        this.etaService = etaService;
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
        this.orderEventRepository = orderEventRepository;
    }

    public Map<String, Object> view(Order order) {
        return view(order, false);
    }

    public Map<String, Object> view(Order order, boolean detailed) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("total", order.getTotal());
        out.put("currency", "INR");
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("customer_id", order.getCustomerId());
        out.put("restaurant_id", order.getRestaurantId());
        out.put("rider_id", order.getRiderId());
        out.put("pickup", point(order.getPickupLat(), order.getPickupLng()));
        out.put("drop", point(order.getDropLat(), order.getDropLng()));
        if (order.getDropAddress() != null) {
            out.put("drop_address", order.getDropAddress());
        }
        out.put("items", items(order.getItemsJson()));
        out.put("surge", order.getSurge());
        out.put("created_at", order.getCreatedAt());
        out.put("updated_at", order.getUpdatedAt());
        putIfPresent(out, "accepted_at", order.getAcceptedAt());
        putIfPresent(out, "ready_at", order.getReadyAt());
        putIfPresent(out, "picked_up_at", order.getPickedUpAt());
        putIfPresent(out, "delivered_at", order.getDeliveredAt());
        if (order.getCancelReason() != null) {
            out.put("cancel_reason", order.getCancelReason());
        }

        EtaService.Eta eta = etaService.estimate(order);
        Map<String, Object> etaJson = new LinkedHashMap<>();
        etaJson.put("eta_minutes", eta.minutes());
        etaJson.put("eta_seconds", eta.seconds());
        etaJson.put("distance_meters", eta.distanceMeters());
        etaJson.put("computed_at", eta.computedAt());
        out.put("eta", etaJson);

        if (order.getRiderId() != null) {
            riderRepository.findById(order.getRiderId()).ifPresent(rider -> out.put("rider", rider(rider)));
        }
        if (detailed) {
            out.put("timeline", timeline(order.getId()));
        }
        return out;
    }

    public Map<String, Object> snapshot(Order order) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", view(order, true));
        if (order.getRiderId() != null) {
            locationStore.get(order.getRiderId()).ifPresent(position -> {
                Map<String, Object> location = point(position.lat(), position.lng());
                location.put("updated_at", java.time.Instant.ofEpochMilli(position.updatedAtMillis()).toString());
                out.put("rider_location", location);
            });
        }
        return out;
    }

    public Map<String, Object> rider(Rider rider) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", rider.getId());
        out.put("name", rider.getName());
        out.put("capacity", rider.getCapacity());
        out.put("active_orders", rider.getActiveOrders());
        out.put("online", rider.isOnline());
        locationStore.get(rider.getId()).ifPresent(position -> {
            out.put("lat", position.lat());
            out.put("lng", position.lng());
            out.put("location_updated_at", java.time.Instant.ofEpochMilli(position.updatedAtMillis()).toString());
        });
        return out;
    }

    public List<Map<String, Object>> timeline(String orderId) {
        List<OrderEvent> events = orderEventRepository.findTop50ByOrderIdOrderByCreatedAtAsc(orderId);
        List<Map<String, Object>> out = new ArrayList<>(events.size());
        for (OrderEvent event : events) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", event.getType());
            if (event.getMessage() != null) {
                item.put("message", event.getMessage());
            }
            if (event.getActorRole() != null) {
                item.put("actor_role", event.getActorRole());
            }
            item.put("at", event.getCreatedAt());
            out.add(item);
        }
        return out;
    }

    private JsonNode items(String itemsJson) {
        if (itemsJson == null || itemsJson.isBlank()) {
            return mapper.createArrayNode();
        }
        try {
            return mapper.readTree(itemsJson);
        } catch (Exception ex) {
            return mapper.createArrayNode();
        }
    }

    private Map<String, Object> point(double lat, double lng) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lat", lat);
        out.put("lng", lng);
        return out;
    }

    private void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }
}
