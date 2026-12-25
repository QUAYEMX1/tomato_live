package com.tomato.live.service;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.service.geo.LocationStore;
import org.springframework.stereotype.Service;

import java.time.Instant;

/** Honest ETA from real distances and the rider's last known position. */
@Service
public class EtaService {

    /** ~25 km/h average city speed for a scooter. */
    private static final double SPEED_METERS_PER_SECOND = 6.9;
    private static final int DEFAULT_PREP_SECONDS = 480;

    private final LocationStore locationStore;

    public EtaService(LocationStore locationStore) {
        this.locationStore = locationStore;
    }

    public record Eta(int seconds, int minutes, double distanceMeters, Instant computedAt) {
    }

    public Eta estimate(Order order) {
        double remaining;
        int dwell;
        var riderPosition = order.getRiderId() == null ? null : locationStore.get(order.getRiderId()).orElse(null);

        if (order.getStatus() == OrderStatus.DELIVERED) {
            return new Eta(0, 0, 0, Instant.now());
        }
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            remaining = LocationStore.distanceMeters(
                    riderPosition != null ? riderPosition.lat() : order.getPickupLat(),
                    riderPosition != null ? riderPosition.lng() : order.getPickupLng(),
                    order.getDropLat(), order.getDropLng());
            dwell = 0;
        } else if (riderPosition != null) {
            remaining = LocationStore.distanceMeters(
                    riderPosition.lat(), riderPosition.lng(), order.getPickupLat(), order.getPickupLng())
                    + LocationStore.distanceMeters(
                    order.getPickupLat(), order.getPickupLng(), order.getDropLat(), order.getDropLng());
            dwell = 120;
        } else {
            remaining = LocationStore.distanceMeters(
                    order.getPickupLat(), order.getPickupLng(), order.getDropLat(), order.getDropLng());
            dwell = DEFAULT_PREP_SECONDS;
        }

        int seconds = (int) Math.ceil(remaining / SPEED_METERS_PER_SECOND) + dwell;
        int minutes = Math.max(1, (int) Math.ceil(seconds / 60.0));
        return new Eta(seconds, minutes, Math.round(remaining), Instant.now());
    }
}
