package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.Offer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.repo.OfferRepository;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.security.AuthPrincipal;
import com.tomato.live.service.EvalService;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.RiderService;
import com.tomato.live.web.ApiException;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Accepting an offer after its 30 second window must never assign the order. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:late-test;DB_CLOSE_DELAY=-1",
        "tomato.rate-limit.enabled=false",
        "tomato.dispatch.offer-ttl-seconds=2"
})
class LateAcceptTest {

    @Autowired
    EvalService evalService;
    @Autowired
    OrderService orderService;
    @Autowired
    RiderService riderService;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    OfferRepository offerRepository;
    @Autowired
    ObjectMapper mapper;

    @SuppressWarnings("unchecked")
    @Test
    void lateAcceptIsRejectedAndTheOrderIsNotAssigned() throws Exception {
        Map<String, Object> actors = evalService.createActors(mapper.readTree("""
                {"riders":1,"restaurants":1,"customers":1,
                 "near":{"lat":13.4000,"lng":77.4000},"rider_capacity":2}
                """));
        String riderId = (String) ((Map<String, Object>) ((List<?>) actors.get("riders")).get(0)).get("id");
        String restaurantId = (String) ((Map<String, Object>) ((List<?>) actors.get("restaurants")).get(0)).get("id");
        String customerId = (String) ((Map<String, Object>) ((List<?>) actors.get("customers")).get(0)).get("id");

        AuthPrincipal customer = new AuthPrincipal(customerId, "customer", "c");
        AuthPrincipal restaurant = new AuthPrincipal(restaurantId, "restaurant", "r");
        Order order = orderService.create(new Dtos.CreateOrder(restaurantId, customerId,
                        List.of(new Dtos.Item("Burger", new BigDecimal("7.50"), 2)), null, null, null, null),
                customer, "late-1").order();
        orderService.transition(order.getId(), "ACCEPTED", restaurant, null);
        orderService.transition(order.getId(), "READY", restaurant, null);

        Offer offer = waitForOffer(order.getId());
        assertThat(offer).isNotNull();

        Thread.sleep(3200); // past the 2 s offer window and several expiry sweeps

        assertThatThrownBy(() -> riderService.accept(riderId, offer.getId()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus().value()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("OFFER_EXPIRED");
                });

        assertThat(offerRepository.findById(offer.getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getRiderId()).isNull();
    }

    private Offer waitForOffer(String orderId) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            List<Offer> offers = offerRepository.findByOrderIdAndStatus(orderId, OfferStatus.PENDING);
            if (!offers.isEmpty()) {
                return offers.get(0);
            }
            Thread.sleep(100);
        }
        return null;
    }
}
