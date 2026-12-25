package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.security.AuthPrincipal;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.PaymentService;
import com.tomato.live.web.ApiException;
import com.tomato.live.web.Dtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M6 - payment webhook: valid signed event is applied once, forged/expired/tampered
 * signatures and replays are rejected, and (in webhook mode) the restaurant cannot
 * accept an unpaid order.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:payment-test;DB_CLOSE_DELAY=-1",
        "tomato.payments-mode=webhook",
        "tomato.rate-limit.enabled=false"
})
class PaymentWebhookTest {

    @Autowired
    PaymentService paymentService;
    @Autowired
    OrderService orderService;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    ObjectMapper mapper;

    private final AuthPrincipal customer = new AuthPrincipal("cus_test", "customer", "c");
    private final AuthPrincipal restaurant = new AuthPrincipal("rst_demo", "restaurant", "r");

    @Test
    void orderCannotBeAcceptedBeforePaymentAndSucceedsAfterwards() {
        Order order = pendingOrder();
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);

        assertThatThrownBy(() -> orderService.transition(order.getId(), "ACCEPTED", restaurant, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus().value()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("PAYMENT_REQUIRED");
                });

        String body = eventBody("evt_" + UUID.randomUUID(), order.getId(), "25.00");
        Map<String, Object> result = paymentService.handle(sign(body), body);
        assertThat(result.get("status")).isEqualTo("processed");
        assertThat(result.get("payment_status")).isEqualTo("PAID");

        orderService.transition(order.getId(), "ACCEPTED", restaurant, null);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus().name())
                .isEqualTo("ACCEPTED");
    }

    @Test
    void forgedTamperedAndExpiredSignaturesAreRejected() {
        Order order = pendingOrder();
        String body = eventBody("evt_" + UUID.randomUUID(), order.getId(), "10.00");

        assertThatThrownBy(() -> paymentService.handle(sign(body).replaceAll("v1=.*", "v1=deadbeef"), body))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("INVALID_SIGNATURE"));

        String tampered = eventBody("evt_" + UUID.randomUUID(), order.getId(), "1.00");
        assertThatThrownBy(() -> paymentService.handle(sign(body), tampered))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("INVALID_SIGNATURE"));

        long old = Instant.now().getEpochSecond() - 4000;
        String expired = "t=" + old + ",v1=" + paymentService.hmacHex(old + "." + body);
        assertThatThrownBy(() -> paymentService.handle(expired, body))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("SIGNATURE_EXPIRED"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus())
                .isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void replayedEventIsRejectedAndAppliedOnlyOnce() {
        Order order = pendingOrder();
        String body = eventBody("evt_" + UUID.randomUUID(), order.getId(), "12.00");
        String signature = sign(body);

        paymentService.handle(signature, body);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getTotal())
                .isEqualByComparingTo("12.00");

        assertThatThrownBy(() -> paymentService.handle(signature, body))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus().value()).isEqualTo(409);
                    assertThat(api.getCode()).isEqualTo("DUPLICATE_EVENT");
                });
    }

    private Order pendingOrder() {
        return orderService.create(new Dtos.CreateOrder("rst_demo", customer.id(),
                        List.of(new Dtos.Item("Pasta", new BigDecimal("10.00"), 1)),
                        null, null, null, null),
                customer, "pay-" + UUID.randomUUID()).order();
    }

    private String eventBody(String eventId, String orderId, String amount) {
        return """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(eventId, orderId, amount).replace("\n", "");
    }

    private String sign(String body) {
        long timestamp = Instant.now().getEpochSecond();
        return "t=" + timestamp + ",v1=" + paymentService.hmacHex(timestamp + "." + body);
    }
}
