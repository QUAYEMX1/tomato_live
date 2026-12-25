package com.tomato.live.domain;

public enum OfferStatus {
    PENDING,
    ACCEPTED,
    REJECTED,
    EXPIRED,
    CANCELLED;

    public boolean isOpen() {
        return this == PENDING;
    }
}
