package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.Offer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OfferRepository;
import com.tomato.live.repo.OrderRepository;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G1 - the dispatch race test. 20 riders with capacity 2 compete for 40 orders;
 * every order must end with exactly one rider and no rider may go over capacity.
 * Then a 41st order must stay unassigned.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:dispatch-test;DB_CLOSE_DELAY=-1",
        "tomato.rate-limit.enabled=false",
        "tomato.dispatch.workers=4",
        "tomato.dispatch.offer-ttl-seconds=20"
})
@SuppressWarnings("unchecked")
class DispatchConcurrencyTest {

    private static final int RIDERS = 20;
    private static final int CAPACITY = 2;
    private static final int ORDERS = RIDERS * CAPACITY;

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
    OfferRepository offerRepository;
    @Autowired
    ObjectMapper mapper;

    @Test
    void noDoubleAssignmentAndNoRiderOverCapacity() throws Exception {
        Map<String, Object> actors = evalService.createActors(mapper.readTree("""
                {"riders":20,"restaurants":1,"customers":1,
                 "near":{"lat":13.5000,"lng":77.5000},"rider_capacity":2}
                """));
        List<Map<String, Object>> riders = (List<Map<String, Object>>) actors.get("riders");
        String restaurantId = (String) ((Map<String, Object>) ((List<?>) actors.get("restaurants")).get(0)).get("id");
        String customerId = (String) ((Map<String, Object>) ((List<?>) actors.get("customers")).get(0)).get("id");
        AuthPrincipal customer = new AuthPrincipal(customerId, "customer", "test customer");
        AuthPrincipal restaurant = new AuthPrincipal(restaurantId, "restaurant", "test restaurant");

        List<String> orderIds = new ArrayList<>();
        for (int i = 0; i < ORDERS; i++) {
            orderIds.add(readyOrder(i, restaurantId, customer, restaurant));
        }

        ExecutorService pool = Executors.newFixedThreadPool(8);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            long assigned = orderRepository.findAllById(orderIds).stream().filter(Order::hasRider).count();
            if (assigned == ORDERS) {
                break;
            }
            List<Future<?>> tasks = new ArrayList<>();
            for (Map<String, Object> rider : riders) {
                String riderId = (String) rider.get("id");
                tasks.add(pool.submit(() -> acceptAll(riderId)));
            }
            for (Future<?> task : tasks) {
                task.get(5, TimeUnit.SECONDS);
            }
            Thread.sleep(100);
        }
        pool.shutdownNow();

        List<Order> orders = orderRepository.findAllById(orderIds);
        assertThat(orders).hasSize(ORDERS);
        assertThat(orders).allMatch(Order::hasRider, "every order got exactly one rider");

        // structural guarantee: an order accepts at most one rider, and one ACCEPTED offer max
        for (Order order : orders) {
            long accepted = offerRepository.findByOrderId(order.getId()).stream()
                    .filter(offer -> offer.getStatus() == OfferStatus.ACCEPTED)
                    .count();
            assertThat(accepted).isLessThanOrEqualTo(1);
        }

        Map<String, Long> perRider = orders.stream()
                .collect(java.util.stream.Collectors.groupingBy(Order::getRiderId,
                        java.util.stream.Collectors.counting()));
        assertThat(perRider).hasSize(RIDERS);
        assertThat(perRider.values()).allMatch(count -> count <= CAPACITY);

        for (Map<String, Object> rider : riders) {
            Rider stored = riderRepository.findById((String) rider.get("id")).orElseThrow();
            assertThat(stored.getActiveOrders()).isLessThanOrEqualTo(stored.getCapacity());
            assertThat(stored.getActiveOrders() + stored.getReservedOrders())
                    .isLessThanOrEqualTo(stored.getCapacity());
        }

        // Capacity is full: a 41st order must not steal a slot.
        String extra = readyOrder(999, restaurantId, customer, restaurant);
        Thread.sleep(3500);
        assertThat(orderRepository.findById(extra).orElseThrow().getRiderId()).isNull();
    }

    private String readyOrder(int index, String restaurantId, AuthPrincipal customer, AuthPrincipal restaurant) {
        Dtos.CreateOrder request = new Dtos.CreateOrder(restaurantId, customer.id(),
                List.of(new Dtos.Item("Pizza", new BigDecimal("9.00"), 1)),
                null, null, null, null);
        Order order = orderService.create(request, customer, "race-" + index).order();
        orderService.transition(order.getId(), "ACCEPTED", restaurant, null);
        orderService.transition(order.getId(), "READY", restaurant, null);
        return order.getId();
    }

    private void acceptAll(String riderId) {
        for (Map<String, Object> offer : riderService.offers(riderId)) {
            try {
                riderService.accept(riderId, (String) offer.get("offer_id"));
            } catch (RuntimeException ignored) {
                // offer expired or was withdrawn because another rider won - expected in a race
            }
        }
    }
}
