package com.tomato.live.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-Sent Events fan-out. One emitter per tracking client, keyed by order id.
 * A slow or dead client is removed instead of blocking the publisher.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final Map<String, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final ObjectMapper mapper;

    public TrackingService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public SseEmitter subscribe(String orderId, Object snapshot) {
        SseEmitter emitter = new SseEmitter(0L);
        Set<SseEmitter> set = subscribers.computeIfAbsent(orderId, key -> ConcurrentHashMap.newKeySet());
        set.add(emitter);
        emitter.onCompletion(() -> remove(orderId, emitter));
        emitter.onTimeout(() -> remove(orderId, emitter));
        emitter.onError(error -> remove(orderId, emitter));
        try {
            emitter.send(SseEmitter.event().name("snapshot").data(toJson(snapshot), MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            remove(orderId, emitter);
        }
        return emitter;
    }

    public void publish(String orderId, String event, Object payload) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set == null || set.isEmpty()) {
            return;
        }
        String json = toJson(payload);
        for (SseEmitter emitter : set) {
            try {
                emitter.send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                remove(orderId, emitter);
            }
        }
    }

    public void close(String orderId) {
        Set<SseEmitter> set = subscribers.remove(orderId);
        if (set == null) {
            return;
        }
        for (SseEmitter emitter : set) {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // client already gone
            }
        }
    }

    public int subscriberCount(String orderId) {
        Set<SseEmitter> set = subscribers.get(orderId);
        return set == null ? 0 : set.size();
    }

    /** Keeps proxies from closing idle SSE connections. */
    @Scheduled(fixedRate = 15_000)
    public void heartbeat() {
        subscribers.forEach((orderId, set) -> {
            for (SseEmitter emitter : set) {
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException ex) {
                    remove(orderId, emitter);
                }
            }
        });
    }

    private void remove(String orderId, SseEmitter emitter) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set != null) {
            set.remove(emitter);
            if (set.isEmpty()) {
                subscribers.remove(orderId, set);
            }
        }
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            log.warn("Could not serialise tracking event", ex);
            return "{}";
        }
    }
}
