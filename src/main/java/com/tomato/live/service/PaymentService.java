package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.TomatoProps;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.PaymentEvent;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.repo.OrderEventRepository;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.PaymentEventRepository;
import com.tomato.live.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Mock payment provider webhooks.
 *
 * <p>Header format: {@code X-Signature: t=<unix seconds>,v1=<hex hmac-sha256>}
 * where the signed payload is exactly {@code "<t>.<raw body>"} (same scheme as Stripe).
 * Two independent replay defences:
 * <ul>
 *   <li>the timestamp must be inside the tolerance window (default 300 s), so an old
 *       captured request is refused even with a valid signature;</li>
 *   <li>every event id is stored once (unique column), so a replayed event is refused
 *       instead of charging/applying twice.</li>
 * </ul>
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final TomatoProps props;
    private final OrderRepository orderRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderEventRepository orderEventRepository;
    private final OrderViewService viewService;
    private final TrackingService trackingService;
    private final ObjectMapper mapper;

    public PaymentService(TomatoProps props, OrderRepository orderRepository,
                          PaymentEventRepository paymentEventRepository,
                          OrderEventRepository orderEventRepository,
                          OrderViewService viewService, TrackingService trackingService, ObjectMapper mapper) {
        this.props = props;
        this.orderRepository = orderRepository;
        this.paymentEventRepository = paymentEventRepository;
        this.orderEventRepository = orderEventRepository;
        this.viewService = viewService;
        this.trackingService = trackingService;
        this.mapper = mapper;
    }

    /** Verifies signature + timestamp. Throws 401 for anything that is not authentic. */
    public void verifySignature(String signatureHeader, String rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SIGNATURE_MISSING",
                    "Missing X-Signature header");
        }
        Long timestamp = null;
        java.util.List<String> signatures = new java.util.ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length != 2) {
                continue;
            }
            if (pair[0].equals("t")) {
                try {
                    timestamp = Long.parseLong(pair[1].trim());
                } catch (NumberFormatException ignored) {
                    timestamp = null;
                }
            } else if (pair[0].equals("v1")) {
                signatures.add(pair[1].trim());
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SIGNATURE_MALFORMED",
                    "X-Signature must look like t=<unix seconds>,v1=<hex digest>");
        }
        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > props.webhookToleranceSeconds()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SIGNATURE_EXPIRED",
                    "Webhook timestamp is outside the allowed tolerance window");
        }
        String expected = hmacHex(timestamp + "." + rawBody);
        boolean valid = signatures.stream().anyMatch(candidate -> constantTimeEquals(expected, candidate));
        if (!valid) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                    "Signature does not match the request body");
        }
    }

    @Transactional
    public Map<String, Object> handle(String signatureHeader, String rawBody) {
        verifySignature(signatureHeader, rawBody);

        JsonNode payload;
        try {
            payload = mapper.readTree(rawBody);
        } catch (Exception ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Body is not valid JSON");
        }
        String eventId = text(payload, "id");
        String type = text(payload, "type");
        if (eventId == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_EVENT_ID", "Webhook body needs an id");
        }
        if (type == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_EVENT_TYPE", "Webhook body needs a type");
        }
        if (paymentEventRepository.existsByEventId(eventId)) {
            throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_EVENT",
                    "Event " + eventId + " was already processed");
        }

        JsonNode data = payload.path("data");
        String dataOrderId = text(data, "order_id");
        String topLevelOrderId = text(payload, "order_id");
        String orderId = dataOrderId != null ? dataOrderId : topLevelOrderId;
        if (orderId == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_ORDER_ID", "Webhook data needs an order_id");
        }
        BigDecimal amount = decimal(data, "amount");

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "No order with id " + orderId));

        switch (type) {
            case "payment.succeeded" -> {
                order.setPaymentStatus(PaymentStatus.PAID);
                if (amount != null && amount.signum() > 0) {
                    order.setTotal(amount.setScale(2, java.math.RoundingMode.HALF_UP));
                }
                orderRepository.save(order);
                paymentEventRepository.save(new PaymentEvent(eventId, type, orderId, amount));
                orderEventRepository.save(new OrderEvent(orderId, "PAYMENT_SUCCEEDED", "system", null,
                        "Payment provider confirmed the payment"));
                log.info("Payment succeeded for order {} (event {})", orderId, eventId);
            }
            case "payment.failed" -> {
                order.setPaymentStatus(PaymentStatus.FAILED);
                orderRepository.save(order);
                paymentEventRepository.save(new PaymentEvent(eventId, type, orderId, amount));
                orderEventRepository.save(new OrderEvent(orderId, "PAYMENT_FAILED", "system", null,
                        "Payment provider reported a failure"));
            }
            default -> {
                paymentEventRepository.save(new PaymentEvent(eventId, type, orderId, amount));
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("status", "ignored");
                response.put("event_id", eventId);
                response.put("type", type);
                return response;
            }
        }

        Order updated = order;
        AfterCommit.run(() -> {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("order_id", updated.getId());
            event.put("payment_status", updated.getPaymentStatus().name());
            trackingService.publish(updated.getId(), "payment", event);
            trackingService.publish(updated.getId(), "status", viewService.view(updated));
        });

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "processed");
        response.put("event_id", eventId);
        response.put("order_id", orderId);
        response.put("payment_status", order.getPaymentStatus().name());
        return response;
    }

    public String hmacHex(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(props.webhookSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not compute the webhook signature", ex);
        }
    }

    private static boolean constantTimeEquals(String expected, String candidate) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return (text == null || text.isBlank()) ? null : text;
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        try {
            return value.isNumber() ? value.decimalValue() : new BigDecimal(value.asText());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
