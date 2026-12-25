package com.tomato.live.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@Tag(name = "Meta", description = "Service landing page")
public class HomeController {

    @GetMapping("/")
    @Operation(summary = "Service landing page with links to the API docs and health check")
    public Map<String, Object> home() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "Tomato Live");
        body.put("description", "Order dispatch and live tracking backend");
        body.put("status", "ok");
        body.put("version", "1.0.0");
        body.put("docs", "/docs");
        body.put("health", "/actuator/health");
        body.put("auth", "Authorization: Bearer <jwt>; test tokens via POST /api/eval/actors");
        body.put("endpoints", List.of(
                "POST /api/orders",
                "POST /api/orders/{id}/status",
                "GET /api/orders/{id}",
                "GET /api/orders/{id}/track (SSE)",
                "POST /api/riders/{id}/location",
                "GET /api/riders/{id}/offers",
                "POST /api/riders/{id}/offers/{offerId}/accept",
                "POST /api/payments/webhook",
                "POST /api/support/ask",
                "POST /api/eval/actors"
        ));
        return body;
    }
}
