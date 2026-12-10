package com.autograder.appapi;

import com.autograder.identity.JwtTokenService;
import com.autograder.identity.OrganizationRepository;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenService tokens;
    private final OrganizationRepository organizations;

    public JwtAuthenticationFilter(JwtTokenService tokens, OrganizationRepository organizations) {
        this.tokens = tokens;
        this.organizations = organizations;
    }

    /** Signup, login and public pages run as the table owner: a leftover token must not scope them to its organization. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return path.startsWith("/api/v1/auth/") || path.startsWith("/api/v1/public/")
                || ("POST".equals(request.getMethod()) && path.equals("/api/v1/organizations"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                var user = tokens.parse(header.substring(7));
                // A suspended organization's tokens stop at once. No principal is set yet, so this lookup runs as
                // the table owner, outside any tenant transaction.
                if (user.organizationId() != null && !organizations.existsByIdAndActiveTrue(user.organizationId())) {
                    throw new IllegalArgumentException("Organization is suspended");
                }
                var authentication = new UsernamePasswordAuthenticationToken(
                        user, null, java.util.List.of(new SimpleGrantedAuthority("ROLE_" + user.role())));
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (JwtException | IllegalArgumentException ignored) {
                // The security chain turns the unauthenticated request into a JSON 401.
            }
        }
        filterChain.doFilter(request, response);
    }
}
