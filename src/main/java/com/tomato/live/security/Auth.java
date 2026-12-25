package com.tomato.live.security;

import com.tomato.live.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Small helper for controllers: who is calling, and may they do this? */
public final class Auth {

    private Auth() {
    }

    public static AuthPrincipal principal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Authentication required");
        }
        return principal;
    }

    public static void requireRole(String role) {
        AuthPrincipal principal = principal();
        if (!principal.is(role) && !principal.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "This action requires the '" + role + "' role");
        }
    }

    public static void requireAnyRole(String... roles) {
        AuthPrincipal principal = principal();
        if (principal.isAdmin()) {
            return;
        }
        for (String role : roles) {
            if (principal.is(role)) {
                return;
            }
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "This action requires one of the roles: " + String.join(", ", roles));
    }

    public static void requireSelf(String riderId) {
        AuthPrincipal principal = principal();
        if (!principal.isAdmin() && !principal.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You can only act as yourself");
        }
    }
}
