package com.tomato.live.api;

import com.tomato.live.security.Auth;
import com.tomato.live.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "Who am I")
public class AuthController {

    @GetMapping("/me")
    @Operation(summary = "Decode the calling token (role and id)")
    public Map<String, Object> me() {
        AuthPrincipal principal = Auth.principal();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", principal.id());
        body.put("role", principal.role());
        body.put("name", principal.name());
        return body;
    }
}
