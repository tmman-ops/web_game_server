package com.fourbanners.server.config;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiError;

/**
 * Session-cookie authentication (sessions persisted by Spring Session JDBC) with
 * session-stored CSRF tokens sent back in the {@code X-CSRF-TOKEN} header. No CORS is configured,
 * so only the same origin can call the API with credentials.
 */
@Configuration
public class SecurityConfig {

    public static final String CSRF_HEADER = "X-CSRF-TOKEN";

    @Bean
    HttpSessionCsrfTokenRepository csrfTokenRepository() {
        HttpSessionCsrfTokenRepository repo = new HttpSessionCsrfTokenRepository();
        repo.setHeaderName(CSRF_HEADER);
        return repo;
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /** PBKDF2-SHA256 (310k iterations); no 72-byte limit, so 128-character passwords are fully used. */
    @Bean
    PasswordEncoder passwordEncoder() {
        String id = "pbkdf2@SpringSecurity_v5_8";
        return new DelegatingPasswordEncoder(id, Map.of(id, Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8()));
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, HttpSessionCsrfTokenRepository csrfRepo,
                                    SecurityContextRepository contextRepo, ObjectMapper mapper) throws Exception {
        http
                .csrf(c -> c.csrfTokenRepository(csrfRepo)
                        // Plain (unmasked) token so the value from GET /api/session is directly usable.
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
                .securityContext(sc -> sc.securityContextRepository(contextRepo))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/api/session", "/api/health", "/api/world", "/api/catalog", "/api/players").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login", "/api/auth/logout", "/api/simulation/create", "/api/simulation/step").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) ->
                                write(res, mapper, 401, "UNAUTHENTICATED", "Sign in to access this resource."))
                        .accessDeniedHandler((req, res, ex) -> {
                            if (ex instanceof CsrfException) {
                                write(res, mapper, 403, "CSRF_INVALID",
                                        "Missing or invalid X-CSRF-TOKEN header; fetch GET /api/session and retry.");
                            } else {
                                write(res, mapper, 403, "FORBIDDEN", "You are not allowed to do that.");
                            }
                        }))
                .requestCache(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(h -> h
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN)));
        return http.build();
    }

    private static void write(HttpServletResponse res, ObjectMapper mapper, int status, String code, String message)
            throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(res.getOutputStream(), new ApiError(code, message));
    }
}
