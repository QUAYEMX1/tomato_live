package com.tomato.live.security;

import com.tomato.live.config.TomatoProps;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

@Service
public class JwtService {

    private final SecretKey key;
    private final long ttlSeconds;

    public JwtService(TomatoProps props) {
        byte[] secret = props.jwtSecret().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes long");
        }
        this.key = Keys.hmacShaKeyFor(secret);
        this.ttlSeconds = props.jwtTtlSeconds();
    }

    public String issue(String role, String id, String name) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(id)
                .claim("role", role)
                .claim("name", name == null ? id : name)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(key)
                .compact();
    }

    public AuthPrincipal parse(String token) throws JwtException {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        String role = claims.get("role", String.class);
        String name = claims.get("name", String.class);
        if (role == null || claims.getSubject() == null) {
            throw new JwtException("Token is missing the role or subject claim");
        }
        return new AuthPrincipal(claims.getSubject(), role, name);
    }
}
