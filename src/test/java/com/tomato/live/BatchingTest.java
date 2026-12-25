package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.RestaurantRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.security.AuthPrincipal;
import com.tomato.live.service.EvalService;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.RiderService;
import com.tomato.live.web.Dtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bonus: batching. The second order of the same route is offered to the rider that is
 * already carrying the first one, flagged batched, while capacity (2) still holds.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:batching-test;DB_CLOSE_DELAY=-1",
        "tomato.rate-limit.enabled=false",
        "tomato.dispatch.offer-ttl-seconds=20"
})
@SuppressWarnings("unchecked")
class BatchingTest {

    @Autowired
    EvalService evalService;
    @Autowired
    OrderService orderService;
    @Autowired
    RiderService riderService;
    @Autowired
    RiderRepository riderRepository;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    RestaurantRepository restaurantRepository;
    @Autowired
    ObjectMapper mapper;

    @Test
    void secondOrderIsStackedOnTheSameRouteAndCapacityIsRespected() throws Exception {
        Map<String, Object> actors = evalService.createActors(mapper.readTree("""
                {"riders":2,"restaurants":1,"customers":1,
                 "near":{"lat":13.3000,"lng":77.3000},"rider_capacity":2}
                """));
        List<Map<String, Object>> riders = (List<Map<String, Object>>) actors.get("riders");
        String riderA = (String) riders.get(0).get("id");
        String riderB = (String) riders.get(1).get("id");
        String restaurantId = (String) ((Map<String, Object>) ((List<?>) actors.get("restaurants")).get(0)).get("id");
        String customerId = (String) ((Map<String, Object>) ((List<?>) actors.get("customers")).get(0)).get("id");
        AuthPrincipal customer = new AuthPrincipal(customerId, "customer", "c");
        AuthPrincipal restaurant = new AuthPrincipal(restaurantId, "restaurant", "r");

        var venue = restaurantRepository.findById(restaurantId).orElseThrow();
        // A is ~110 m from the restaurant, B is ~4.3 km away (still inside the 5 km radius)
        riderService.ping(riderA, new Dtos.LocationPing(venue.getLat() + 0.001, venue.getLng(), null, null));
        riderService.ping(riderB, new Dtos.LocationPing(venue.getLat() + 0.039, venue.getLng(), null, null));

        String first = placeOrder("batch-a", customer, restaurant, restaurantId);
        Map<String, Object> offerA = waitForOffer(riderA);
        assertThat(offerA).as("first offer goes to the nearest rider").isNotNull();
        assertThat(offerA.get("batched")).isEqualTo(false);
        riderService.accept(riderA, (String) offerA.get("offer_id"));

        String second = placeOrder("batch-b", customer, restaurant, restaurantId);
        Map<String, Object> stacked = waitForOffer(riderA);
        assertThat(stacked).as("the second order is offered to the rider already on the route").isNotNull();
        assertThat(stacked.get("batched")).isEqualTo(true);
        assertThat(stacked.get("order_id")).isEqualTo(second);
        riderService.accept(riderA, (String) stacked.get("offer_id"));

        Rider rider = riderRepository.findById(riderA).orElseThrow();
        assertThat(rider.getActiveOrders()).isEqualTo(2);
        assertThat(rider.getCapacity()).isEqualTo(2);

        // A is full now: a third order must go to B, never over A's capacity.
        String third = placeOrder("batch-c", customer, restaurant, restaurantId);
        Map<String, Object> offerB = waitForOffer(riderB);
        assertThat(offerB).as("third order goes to the other rider").isNotNull();
        assertThat(offerB.get("order_id")).isEqualTo(third);
        assertThat(orderRepository.findById(third).orElseThrow().getRiderId()).isNull();
        assertThat(orderRepository.findById(first).orElseThrow().getRiderId()).isEqualTo(riderA);
        assertThat(orderRepository.findById(second).orElseThrow().getRiderId()).isEqualTo(riderA);
    }

    private String placeOrder(String key, AuthPrincipal customer, AuthPrincipal restaurant, String restaurantId) {
        Order order = orderService.create(new Dtos.CreateOrder(restaurantId, customer.id(),
                List.of(new Dtos.Item("Pizza", new BigDecimal("9.00"), 1)), null, null, null, null),
                customer, key).order();
        orderService.transition(order.getId(), "ACCEPTED", restaurant, null);
        orderService.transition(order.getId(), "READY", restaurant, null);
        return order.getId();
    }

    private Map<String, Object> waitForOffer(String riderId) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            List<Map<String, Object>> offers = riderService.offers(riderId);
            if (!offers.isEmpty()) {
                return offers.get(0);
            }
            Thread.sleep(100);
        }
        return null;
    }
}
