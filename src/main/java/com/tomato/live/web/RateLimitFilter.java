package com.tomato.live.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.TomatoProps;
import com.tomato.live.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token-bucket rate limiting per caller and per endpoint class. Kept deliberately
 * small (no external store): the limit is a burst guard, not a billing meter.
 */
@Component
@Order(SecurityProperties.DEFAULT_FILTER_ORDER + 20)
public class RateLimitFilter extends OncePerRequestFilter {

    private final TomatoProps props;
    private final ObjectMapper mapper;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(TomatoProps props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !props.rateLimit().enabled() || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String caller = caller(request);
        String group;
        double rate;
        if ("POST".equalsIgnoreCase(request.getMethod())
                && "/api/orders".equals(request.getRequestURI())) {
            group = "orders";
            rate = props.rateLimit().orderPerSecond();
        } else if (request.getRequestURI().startsWith("/api/riders/")
                && request.getRequestURI().endsWith("/location")) {
            group = "pings";
            rate = props.rateLimit().pingPerSecond();
        } else {
            group = "default";
            rate = props.rateLimit().defaultPerSecond();
        }

        Bucket bucket = buckets.computeIfAbsent(caller + "|" + group, key -> new Bucket(rate));
        if (!bucket.take(rate)) {
            response.setStatus(429);
            response.setHeader("Retry-After", "1");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", "RATE_LIMITED");
            error.put("message", "Too many requests, slow down");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", error);
            body.put("path", request.getRequestURI());
            body.put("timestamp", java.time.Instant.now().toString());
            mapper.writeValue(response.getOutputStream(), body);
            return;
        }
        chain.doFilter(request, response);
    }

    private String caller(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal.role() + ":" + principal.id();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private static final class Bucket {
        private double tokens;
        private long updatedNanos;
        private final double burst;

        Bucket(double ratePerSecond) {
            this.burst = Math.max(5, ratePerSecond);
            this.tokens = burst;
            this.updatedNanos = System.nanoTime();
        }

        synchronized boolean take(double ratePerSecond) {
            long now = System.nanoTime();
            double elapsedSeconds = (now - updatedNanos) / 1_000_000_000.0;
            updatedNanos = now;
            tokens = Math.min(burst, tokens + elapsedSeconds * ratePerSecond);
            if (tokens < 1.0) {
                return false;
            }
            tokens -= 1.0;
            return true;
        }
    }
}
