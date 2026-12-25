package com.tomato.live.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.live.config.TomatoProps;
import com.tomato.live.service.EvalService;
import com.tomato.live.web.ApiException;
import com.tomato.live.web.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** Eval-only hooks. Disabled by setting EVAL_HOOKS_ENABLED=false. */
@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval hooks", description = "Actor factory used by the automated evaluation")
public class EvalController {

    private final EvalService evalService;
    private final TomatoProps props;

    public EvalController(EvalService evalService, TomatoProps props) {
        this.evalService = evalService;
        this.props = props;
    }

    @PostMapping("/actors")
    @Operation(summary = "Create riders, restaurants and customers with ready-to-use JWTs")
    public Map<String, Object> actors(@RequestBody JsonNode body) {
        requireEnabled();
        return evalService.createActors(body);
    }

    @PostMapping("/token")
    @Operation(summary = "Mint a JWT for manual testing (same flag as the actor hook)")
    public Map<String, Object> token(@RequestBody Dtos.TokenRequest request) {
        requireEnabled();
        String token = evalService.token(request.role(), request.id(), request.name());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("token_type", "Bearer");
        body.put("expires_in", props.jwtTtlSeconds());
        return body;
    }

    private void requireEnabled() {
        if (!props.evalHooks()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Eval hooks are disabled on this deployment");
        }
    }
}
