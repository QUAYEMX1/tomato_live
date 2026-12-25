package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.live.config.TomatoProps;
import com.tomato.live.domain.Customer;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.CustomerRepository;
import com.tomato.live.repo.RestaurantRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.service.geo.LocationStore;
import com.tomato.live.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Test/eval hooks, exactly as specified by the brief. Must be protected by an env
 * flag in a real deployment (EVAL_HOOKS_ENABLED), because it mints identities.
 */
@Service
public class EvalService {

    private static final Set<String> ROLES = Set.of("customer", "restaurant", "rider", "admin");
    private static final double JITTER_DEGREES = 0.012; // roughly 1.3 km

    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final JwtService jwtService;
    private final LocationStore locationStore;
    private final TomatoProps props;

    public EvalService(RiderRepository riderRepository, RestaurantRepository restaurantRepository,
                       CustomerRepository customerRepository, JwtService jwtService,
                       LocationStore locationStore, TomatoProps props) {
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
        this.props = props;
    }

    @Transactional
    public Map<String, Object> createActors(JsonNode body) {
        int riderCount = clamp(body.path("riders").asInt(0));
        int restaurantCount = clamp(body.path("restaurants").asInt(0));
        int customerCount = clamp(body.path("customers").asInt(0));
        int capacity = body.path("rider_capacity").asInt(2);
        if (capacity <= 0) {
            capacity = 2;
        }
        double nearLat = body.path("near").path("lat").asDouble(props.defaultLat());
        double nearLng = body.path("near").path("lng").asDouble(props.defaultLng());
        if (nearLat == 0 && nearLng == 0) {
            nearLat = props.defaultLat();
            nearLng = props.defaultLng();
        }

        Instant now = Instant.now();
        List<Map<String, Object>> riders = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            String id = Ids.actor("rdr");
            String name = "Rider " + id.substring(id.length() - 4);
            Rider rider = new Rider();
            rider.setId(id);
            rider.setName(name);
            rider.setCapacity(capacity);
            rider.setOnline(true);
            rider.setLastSeenAt(now);
            riderRepository.save(rider);
            double lat = jitter(nearLat);
            double lng = jitter(nearLng);
            locationStore.update(id, lat, lng, null);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("token", jwtService.issue("rider", id, name));
            item.put("capacity", capacity);
            item.put("lat", lat);
            item.put("lng", lng);
            riders.add(item);
        }

        List<Map<String, Object>> restaurants = new ArrayList<>(restaurantCount);
        for (int i = 0; i < restaurantCount; i++) {
            String id = Ids.actor("rst");
            String name = "Tomato Kitchen " + id.substring(id.length() - 4);
            restaurantRepository.save(new Restaurant(id, name, jitter(nearLat), jitter(nearLng)));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("token", jwtService.issue("restaurant", id, name));
            item.put("name", name);
            restaurants.add(item);
        }

        List<Map<String, Object>> customers = new ArrayList<>(customerCount);
        for (int i = 0; i < customerCount; i++) {
            String id = Ids.actor("cus");
            String name = "Customer " + id.substring(id.length() - 4);
            customerRepository.save(new Customer(id, name, jitter(nearLat), jitter(nearLng)));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("token", jwtService.issue("customer", id, name));
            item.put("name", name);
            customers.add(item);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("riders", riders);
        response.put("restaurants", restaurants);
        response.put("customers", customers);
        return response;
    }

    public String token(String role, String id, String name) {
        String normalized = role == null ? "" : role.trim().toLowerCase();
        if (!ROLES.contains(normalized)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE",
                    "role must be one of customer, restaurant, rider, admin");
        }
        if (id == null || id.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_ID", "id is required");
        }
        return jwtService.issue(normalized, id.trim(), name == null ? id.trim() : name);
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(value, 5000));
    }

    private static double jitter(double center) {
        return Math.round((center + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * JITTER_DEGREES) * 1e6)
                / 1e6;
    }
}
