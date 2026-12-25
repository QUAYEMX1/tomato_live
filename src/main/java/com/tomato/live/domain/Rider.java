package com.tomato.live.domain;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(length = 40)
    private String id;

    private String name;

    @Column(nullable = false)
    private int capacity = 2;

    /** Orders the rider is currently carrying (READY with rider assigned, PICKED_UP). */
    @Column(name = "active_orders", nullable = false)
    private int activeOrders;

    /** Slots held by a live offer, so parallel dispatch can never exceed capacity. */
    @Column(name = "reserved_orders", nullable = false)
    private int reservedOrders;

    @Column(nullable = false)
    private boolean online;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "total_deliveries", nullable = false)
    private int totalDeliveries;

    public Rider() {
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public int getCapacity() {
        return capacity;
    }

    public void setCapacity(int capacity) {
        this.capacity = capacity;
    }

    public int getActiveOrders() {
        return activeOrders;
    }

    public void setActiveOrders(int activeOrders) {
        this.activeOrders = activeOrders;
    }

    public int getReservedOrders() {
        return reservedOrders;
    }

    public void setReservedOrders(int reservedOrders) {
        this.reservedOrders = reservedOrders;
    }

    public boolean isOnline() {
        return online;
    }

    public void setOnline(boolean online) {
        this.online = online;
    }

    public Instant getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(Instant lastSeenAt) {
        this.lastSeenAt = lastSeenAt;
    }

    public int getTotalDeliveries() {
        return totalDeliveries;
    }

    public void setTotalDeliveries(int totalDeliveries) {
        this.totalDeliveries = totalDeliveries;
    }

    public boolean hasFreeSlot() {
        return activeOrders + reservedOrders < capacity;
    }
}
