package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

/** Append-only audit log used by tracking, support answers and ops diagnostics. */
@Entity
@Table(name = "order_events", indexes = {
        @Index(name = "idx_events_order", columnList = "order_id,created_at")
})
public class OrderEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false, length = 40)
    private String orderId;

    @Column(nullable = false, length = 60)
    private String type;

    @Column(name = "actor_role", length = 20)
    private String actorRole;

    @Column(name = "actor_id", length = 40)
    private String actorId;

    @Column(length = 400)
    private String message;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public OrderEvent() {
    }

    public OrderEvent(String orderId, String type, String actorRole, String actorId, String message) {
        this.orderId = orderId;
        this.type = type;
        this.actorRole = actorRole;
        this.actorId = actorId;
        this.message = message;
        this.createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public String getOrderId() {
        return orderId;
    }

    public String getType() {
        return type;
    }

    public String getActorRole() {
        return actorRole;
    }

    public String getActorId() {
        return actorId;
    }

    public String getMessage() {
        return message;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
