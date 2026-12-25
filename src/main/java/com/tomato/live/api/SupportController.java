package com.tomato.live.api;

import com.tomato.live.security.Auth;
import com.tomato.live.service.SupportService;
import com.tomato.live.web.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "Grounded order support answers and delay classification")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Answer 'where is my order?' / 'why is it late?' from real order data")
    public Map<String, Object> ask(@RequestBody Dtos.Ask request) {
        return supportService.ask(request);
    }

    @PostMapping("/classify-delay")
    @Operation(summary = "Classify the delay reasons of one order for ops")
    public Map<String, Object> classify(@RequestBody Dtos.Ask request) {
        return supportService.classify(request.orderId());
    }

    @GetMapping("/ops/delays")
    @Operation(summary = "All late orders with classified delay reasons (admin)")
    public Map<String, Object> opsDelays() {
        Auth.requireRole("admin");
        return supportService.opsDelays();
    }
}
