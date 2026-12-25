package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record TomatoProps(
        String jwtSecret,
        long jwtTtlSeconds,
        String webhookSecret,
        long webhookToleranceSeconds,
        boolean evalHooks,
        String paymentsMode,
        double defaultLat,
        double defaultLng,
        Dispatch dispatch,
        RateLimit rateLimit
) {
    public record Dispatch(
            long radiusMeters,
            int offerTtlSeconds,
            int workers,
            int maxCandidates,
            int offlineAfterSeconds,
            long batchRadiusMeters
    ) {
    }

    public record RateLimit(
            boolean enabled,
            int orderPerSecond,
            int pingPerSecond,
            int defaultPerSecond
    ) {
    }

    public boolean webhookPaymentMode() {
        return "webhook".equalsIgnoreCase(paymentsMode);
    }
}
