package com.tomato.live.security;

public record AuthPrincipal(String id, String role, String name) {

    public boolean is(String role) {
        return role.equalsIgnoreCase(this.role);
    }

    public boolean isAdmin() {
        return is("admin");
    }
}
