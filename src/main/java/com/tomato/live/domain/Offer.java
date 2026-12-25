package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * One dispatch offer: "rider X, please take order Y". The rider has 30 seconds to
 * accept; while the offer is PENDING the rider's capacity slot is reserved.
 */
@Entity
@Table(name = "offers", indexes = {
        @Index(name = "idx_offers_order", columnList = "order_id"),
        @Index(name = "idx_offers_rider", columnList = "rider_id"),
        @Index(name = "idx_offers_status_expiry", columnList = "status,expires_at")
})
public class Offer {

    @Id
    @Column(length = 40)
    private String id;

    @Column(name = "order_id", nullable = false, length = 40)
    private String orderId;

    @Column(name = "rider_id", nullable = false, length = 40)
    private String riderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OfferStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "distance_meters")
    private double distanceMeters;

    private double surge = 1.0;

    /** True when this offer is stacked onto a rider that is already carrying an order. */
    private boolean batched;

    public Offer() {
    }

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        if (status == null) {
            status = OfferStatus.PENDING;
        }
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getRiderId() {
        return riderId;
    }

    public void setRiderId(String riderId) {
        this.riderId = riderId;
    }

    public OfferStatus getStatus() {
        return status;
    }

    public void setStatus(OfferStatus status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public double getDistanceMeters() {
        return distanceMeters;
    }

    public void setDistanceMeters(double distanceMeters) {
        this.distanceMeters = distanceMeters;
    }

    public double getSurge() {
        return surge;
    }

    public void setSurge(double surge) {
        this.surge = surge;
    }

    public boolean isBatched() {
        return batched;
    }

    public void setBatched(boolean batched) {
        this.batched = batched;
    }
}
