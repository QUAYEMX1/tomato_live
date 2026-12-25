package com.tomato.live.domain;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }

    /**
     * The only legal transitions of the order state machine.
     * PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED, with cancellation
     * allowed until the food is picked up.
     */
    public boolean canTransitionTo(OrderStatus next) {
        if (next == null) {
            return false;
        }
        return switch (this) {
            case PLACED -> next == ACCEPTED || next == CANCELLED;
            case ACCEPTED -> next == READY || next == CANCELLED;
            case READY -> next == PICKED_UP || next == CANCELLED;
            case PICKED_UP -> next == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    public boolean cancellable() {
        return this == PLACED || this == ACCEPTED || this == READY;
    }
}
