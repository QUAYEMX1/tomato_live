package com.tomato.live.api;

import com.tomato.live.security.Auth;
import com.tomato.live.service.DispatchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/dispatch")
@Tag(name = "Dispatch", description = "Dispatch insights (surge, supply/demand)")
public class DispatchController {

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/insights")
    @Operation(summary = "Live surge factor, waiting orders, available riders (admin)")
    public Map<String, Object> insights() {
        Auth.requireRole("admin");
        return dispatchService.insights();
    }
}
