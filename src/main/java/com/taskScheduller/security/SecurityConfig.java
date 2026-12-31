package com.taskScheduller.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * API key authentication with three roles. Every route is listed with the lowest role it needs;
 * anything not listed is denied, so a new endpoint stays closed until someone decides who may
 * call it.
 *
 * <pre>
 * GET  /build-info                  public (deployment checks)
 * GET  /actuator/health/**          public (load balancer and container probes; no details)
 * GET  /actuator/prometheus         READER (metrics scraper sends a READER key)
 * GET  /workflows, /workflows/{id}  READER
 * GET  /executions/{id}             READER
 * POST /workflows/{id}/executions   OPERATOR
 * POST /workflows                   ADMIN (a workflow can call external hosts)
 * anything else                     denied
 * </pre>
 *
 * <p>Only active in a servlet web application, so tests that start the context without a web
 * server ({@code WebEnvironment.NONE}) are not affected.
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    ApiKeyRegistry apiKeyRegistry(@Value("${aris.security.api-keys:}") String config) {
        ApiKeyRegistry registry = ApiKeyRegistry.parse(config);
        if (registry.isEmpty()) {
            log.warn("No API keys configured (ARIS_API_KEYS): every endpoint except /build-info and /actuator/health answers 401");
        } else {
            log.info("Loaded {} API key(s)", registry.size());
        }
        return registry;
    }

    @Bean
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http, ApiKeyRegistry registry) throws Exception {
        JsonSecurityErrorHandler errors = new JsonSecurityErrorHandler();

        http
                // Clients send a header, not a cookie, so cross-site request forgery does not apply.
                .csrf(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ApiKeyAuthenticationFilter(registry), UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(errors)
                        .accessDeniedHandler(errors))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/build-info").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                        .hasRole(ApiRole.READER.name())
                        .requestMatchers(HttpMethod.GET, "/workflows", "/workflows/*", "/executions/*")
                        .hasRole(ApiRole.READER.name())
                        .requestMatchers(HttpMethod.POST, "/workflows/*/executions")
                        .hasRole(ApiRole.OPERATOR.name())
                        .requestMatchers(HttpMethod.POST, "/workflows")
                        .hasRole(ApiRole.ADMIN.name())
                        .anyRequest().denyAll());

        return http.build();
    }
}
