package com.autograder.identity;

import com.autograder.shared.AuthenticatedUser;
import com.autograder.shared.UserRole;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import javax.crypto.SecretKey;

public class JwtTokenService {

    private final SecretKey key;
    private final long expirationMs;

    public JwtTokenService(String secret, long expirationMs) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("JWT secret must be at least 256 bits");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
    }

    /** organizationSlug is null only for the platform owner, who has no organization. */
    public String generate(User user, String organizationSlug) {
        Date now = new Date();
        return Jwts.builder()
                .subject(user.getId().toString())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .claim("org", user.getOrganizationId() == null ? null : user.getOrganizationId().toString())
                .claim("orgSlug", organizationSlug)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expirationMs))
                .signWith(key)
                .compact();
    }

    public AuthenticatedUser parse(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build()
                .parseSignedClaims(token).getPayload();
        UserRole role = UserRole.valueOf(claims.get("role", String.class));
        String organization = claims.get("org", String.class);
        if (organization == null && role != UserRole.PLATFORM_ADMIN) {
            throw new IllegalArgumentException("Token has no organization");
        }
        return new AuthenticatedUser(
                java.util.UUID.fromString(claims.getSubject()),
                claims.get("email", String.class),
                role,
                organization == null ? null : java.util.UUID.fromString(organization),
                claims.get("orgSlug", String.class));
    }

    public long getExpirationMs() {
        return expirationMs;
    }
}
