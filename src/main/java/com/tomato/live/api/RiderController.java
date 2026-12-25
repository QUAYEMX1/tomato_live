package com.tomato.live.api;

import com.tomato.live.security.Auth;
import com.tomato.live.service.RiderService;
import com.tomato.live.web.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Location pings, dispatch offers and acceptance")
public class RiderController {

    private final RiderService riderService;

    public RiderController(RiderService riderService) {
        this.riderService = riderService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest a rider location ping (expected every 5 seconds)")
    public Map<String, Object> ping(@PathVariable String id, @RequestBody Dtos.LocationPing ping) {
        Auth.requireAnyRole("rider");
        Auth.requireSelf(id);
        return riderService.ping(id, ping);
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "Pending offers for this rider")
    public Map<String, Object> offers(@PathVariable String id) {
        Auth.requireAnyRole("rider");
        Auth.requireSelf(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("offers", riderService.offers(id));
        return body;
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept an offer (must happen inside the 30 second window)")
    public Map<String, Object> accept(@PathVariable String id, @PathVariable String offerId) {
        Auth.requireAnyRole("rider");
        Auth.requireSelf(id);
        return riderService.accept(id, offerId);
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Decline an offer; the order is re-dispatched")
    public Map<String, Object> reject(@PathVariable String id, @PathVariable String offerId) {
        Auth.requireAnyRole("rider");
        Auth.requireSelf(id);
        return riderService.reject(id, offerId);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Rider profile with capacity and last known location")
    public Map<String, Object> profile(@PathVariable String id) {
        Auth.requireAnyRole("rider");
        Auth.requireSelf(id);
        return riderService.profile(id);
    }
}
