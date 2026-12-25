package com.tomato.live.web;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;

/** Request payloads. snake_case is the documented shape, camelCase is accepted as an alias. */
public final class Dtos {

    private Dtos() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateOrder(
            @JsonAlias({"restaurant_id", "restaurantId"}) String restaurantId,
            @JsonAlias({"customer_id", "customerId"}) String customerId,
            List<Item> items,
            @JsonAlias({"total", "amount"}) BigDecimal total,
            @JsonAlias({"drop", "destination", "drop_location"}) Point drop,
            @JsonAlias({"address", "drop_address"}) String address,
            @JsonAlias({"idempotency_key"}) String idempotencyKey
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(
            @JsonAlias({"name", "title"}) String name,
            @JsonAlias({"price", "unit_price"}) BigDecimal price,
            @JsonAlias({"qty", "quantity", "count"}) Integer qty
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Point(
            @JsonAlias({"lat", "latitude"}) Double lat,
            @JsonAlias({"lng", "lon", "longitude"}) Double lng
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StatusChange(
            @JsonAlias({"status", "to"}) String status,
            @JsonAlias({"reason", "message"}) String reason
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LocationPing(
            @JsonAlias({"lat", "latitude"}) Double lat,
            @JsonAlias({"lng", "lon", "longitude"}) Double lng,
            @JsonAlias({"heading", "bearing"}) Double heading,
            Double accuracy
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Ask(
            @JsonAlias({"order_id", "orderId"}) String orderId,
            @JsonAlias({"question", "message", "q"}) String question
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenRequest(String role, String id, String name) {
    }
}
