package com.taskScheduller.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Reads the {@value #HEADER} header and, when the key is known, marks the request as
 * authenticated with the key's role. It never rejects a request itself: an unknown or missing
 * key leaves the request anonymous, and the URL rules in {@link SecurityConfig} decide whether
 * the route needs a role (401) or not.
 *
 * <p>Not a Spring bean on purpose: Spring Boot registers every {@code Filter} bean as a servlet
 * filter, and this one must run only inside the security filter chain.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-API-Key";

    private final ApiKeyRegistry registry;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    public ApiKeyAuthenticationFilter(ApiKeyRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain
    ) throws ServletException, IOException {
        registry.authenticate(request.getHeader(HEADER)).ifPresent(principal -> {
            SecurityContext context = contextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    principal, null, principal.role().authorities()));
            contextHolder.setContext(context);
        });
        chain.doFilter(request, response);
    }
}
