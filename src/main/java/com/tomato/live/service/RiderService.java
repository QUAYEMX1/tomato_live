package com.tomato.live.service;

import com.tomato.live.domain.Offer;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.geo.LocationStore;
import com.tomato.live.web.ApiException;
import com.tomato.live.web.Dtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Rider side of the API: location pings, offers, accept/reject. */
@Service
public class RiderService {

    private static final Logger log = LoggerFactory.getLogger(RiderService.class);

    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final OfferService offerService;
    private final DispatchService dispatchService;
    private final LocationStore locationStore;
    private final EtaService etaService;
    private final OrderViewService viewService;
    private final TrackingService trackingService;

    public RiderService(RiderRepository riderRepository, OrderRepository orderRepository,
                        OfferService offerService, DispatchService dispatchService,
                        LocationStore locationStore, EtaService etaService,
                        OrderViewService viewService, TrackingService trackingService) {
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.offerService = offerService;
        this.dispatchService = dispatchService;
        this.locationStore = locationStore;
        this.etaService = etaService;
        this.viewService = viewService;
        this.trackingService = trackingService;
    }

    /**
     * Location ingestion. The ping itself is an in-memory O(1) write; the database is
     * only touched to flip the rider online and (at most every 10 s) refresh last_seen,
     * so 50k riders pinging every 5 s do not hammer the write path.
     */
    @Transactional
    public Map<String, Object> ping(String riderId, Dtos.LocationPing ping) {
        if (ping == null || ping.lat() == null || ping.lng() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LOCATION", "lat and lng are required");
        }
        if (ping.lat() < -90 || ping.lat() > 90 || ping.lng() < -180 || ping.lng() > 180) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LOCATION", "Coordinates out of range");
        }
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND",
                        "No rider with id " + riderId));

        locationStore.update(riderId, ping.lat(), ping.lng(), ping.heading());

        Instant now = Instant.now();
        boolean shouldPersist = !rider.isOnline() || rider.getLastSeenAt() == null
                || rider.getLastSeenAt().isBefore(now.minusSeconds(10));
        if (shouldPersist) {
            rider.setOnline(true);
            rider.setLastSeenAt(now);
            riderRepository.save(rider);
        }

        List<Order> active = orderRepository.findByRiderIdAndStatusIn(riderId,
                List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        List<Map<String, Object>> orders = new ArrayList<>();
        for (Order order : active) {
            EtaService.Eta eta = etaService.estimate(order);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("id", order.getId());
            summary.put("status", order.getStatus().name());
            summary.put("eta_minutes", eta.minutes());
            summary.put("eta_seconds", eta.seconds());
            orders.add(summary);
        }

        if (!active.isEmpty()) {
            AfterCommit.run(() -> {
                for (Order order : active) {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("order_id", order.getId());
                    event.put("rider_id", riderId);
                    event.put("lat", ping.lat());
                    event.put("lng", ping.lng());
                    EtaService.Eta eta = etaService.estimate(order);
                    event.put("eta_minutes", eta.minutes());
                    event.put("eta_seconds", eta.seconds());
                    event.put("at", Instant.now());
                    trackingService.publish(order.getId(), "rider_location", event);
                    trackingService.publish(order.getId(), "eta", Map.of(
                            "order_id", order.getId(),
                            "eta_minutes", eta.minutes(),
                            "eta_seconds", eta.seconds(),
                            "distance_meters", eta.distanceMeters()));
                }
            });
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", true);
        response.put("rider_id", riderId);
        response.put("online", true);
        response.put("lat", ping.lat());
        response.put("lng", ping.lng());
        response.put("last_seen", now);
        response.put("orders", orders);
        return response;
    }

    public List<Map<String, Object>> offers(String riderId) {
        riderRepository.findById(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND",
                        "No rider with id " + riderId));
        Instant now = Instant.now();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Offer offer : offerService.pendingForRider(riderId)) {
            Order order = orderRepository.findById(offer.getOrderId()).orElse(null);
            if (order == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", offer.getId());
            item.put("order_id", order.getId());
            item.put("status", offer.getStatus().name());
            item.put("expires_at", offer.getExpiresAt());
            item.put("expires_in_seconds", Math.max(0,
                    offer.getExpiresAt().getEpochSecond() - now.getEpochSecond()));
            item.put("batched", offer.isBatched());
            item.put("surge", offer.getSurge());
            item.put("pickup_distance_meters", offer.getDistanceMeters());
            item.put("total", order.getTotal());
            item.put("restaurant_id", order.getRestaurantId());
            item.put("pickup", Map.of("lat", order.getPickupLat(), "lng", order.getPickupLng()));
            item.put("drop", Map.of("lat", order.getDropLat(), "lng", order.getDropLng()));
            item.put("drop_address", order.getDropAddress());
            out.add(item);
        }
        return out;
    }

    public Map<String, Object> accept(String riderId, String offerId) {
        Offer offer = offerService.accept(riderId, offerId);
        Order order = orderRepository.findById(offer.getOrderId()).orElse(null);
        Rider rider = riderRepository.findById(riderId).orElse(null);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("offer_id", offer.getId());
        response.put("order_id", offer.getOrderId());
        response.put("rider_id", riderId);
        response.put("status", offer.getStatus().name());
        response.put("accepted_at", Instant.now());
        response.put("batched", offer.isBatched());
        if (rider != null) {
            response.put("active_orders", rider.getActiveOrders());
            response.put("capacity", rider.getCapacity());
        }
        if (order != null) {
            response.put("order", viewService.view(order));
        }
        log.info("Rider {} accepted offer {} for order {}", riderId, offerId, offer.getOrderId());
        return response;
    }

    public Map<String, Object> reject(String riderId, String offerId) {
        offerService.findForRider(riderId, offerId).ifPresent(offer ->
                offerService.reject(riderId, offerId));
        Offer offer = offerService.find(offerId).orElse(null);
        if (offer != null) {
            dispatchService.enqueue(offer.getOrderId(), dispatchService.currentSurge());
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("offer_id", offerId);
        response.put("status", "REJECTED");
        return response;
    }

    public Map<String, Object> profile(String riderId) {
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND",
                        "No rider with id " + riderId));
        return viewService.rider(rider);
    }
}
