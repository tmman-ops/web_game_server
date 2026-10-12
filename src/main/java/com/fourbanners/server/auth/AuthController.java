package com.fourbanners.server.auth;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.admin.AdminAccess;
import com.fourbanners.server.config.GameProperties;

@RestController
public class AuthController {

    public record Credentials(String username, String password, String countryId) {
    }

    public record UserDto(String id, String username, boolean admin) {
    }

    public record SessionResponse(boolean authenticated, String csrfToken, UserDto user) {
    }

    private final AuthService auth;
    private final AuthThrottle throttle;
    private final SecurityContextRepository contextRepo;
    private final HttpSessionCsrfTokenRepository csrfRepo;
    private final GameProperties props;
    private final AdminAccess adminAccess;

    public AuthController(AuthService auth, AuthThrottle throttle, SecurityContextRepository contextRepo,
                          HttpSessionCsrfTokenRepository csrfRepo, GameProperties props, AdminAccess adminAccess) {
        this.auth = auth;
        this.throttle = throttle;
        this.contextRepo = contextRepo;
        this.csrfRepo = csrfRepo;
        this.props = props;
        this.adminAccess = adminAccess;
    }

    @GetMapping("/api/session")
    SessionResponse session(HttpServletRequest request, Authentication authentication) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        String csrf = token != null ? token.getToken() : null;
        if (authentication != null && authentication.getPrincipal() instanceof GamePrincipal p) {
            return new SessionResponse(true, csrf, new UserDto(String.valueOf(p.userId()), p.username(), adminAccess.isAdmin(p.userId())));
        }
        return new SessionResponse(false, csrf, null);
    }

    @PostMapping("/api/auth/register")
    SessionResponse register(@RequestBody(required = false) Credentials body, HttpServletRequest request,
                             HttpServletResponse response) {
        throttle.checkRegistrationAllowed(request.getRemoteAddr());
        Credentials c = body != null ? body : new Credentials(null, null, null);
        return signIn(auth.register(c.username(), c.password(), c.countryId()), request, response);
    }

    @PostMapping("/api/auth/login")
    SessionResponse login(@RequestBody(required = false) Credentials body, HttpServletRequest request,
                          HttpServletResponse response) {
        Credentials c = body != null ? body : new Credentials(null, null, null);
        throttle.checkLoginAllowed(request.getRemoteAddr(), c.username());
        GamePrincipal p;
        try {
            p = auth.authenticate(c.username(), c.password());
        } catch (ApiException e) {
            throttle.recordLoginFailure(c.username());
            throw e;
        }
        return signIn(p, request, response);
    }

    @PostMapping("/api/auth/logout")
    Map<String, Boolean> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    private SessionResponse signIn(GamePrincipal p, HttpServletRequest request, HttpServletResponse response) {
        // Prevent session fixation, then persist the security context in the (JDBC) session.
        request.getSession(true);
        request.changeSessionId();
        HttpSession session = request.getSession();
        session.setMaxInactiveInterval((int) props.authenticatedSessionTimeout().toSeconds());
        Authentication authn = UsernamePasswordAuthenticationToken.authenticated(p, null,
                List.of(new SimpleGrantedAuthority("ROLE_PLAYER")));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authn);
        SecurityContextHolder.setContext(context);
        contextRepo.saveContext(context, request, response);
        // Rotate the CSRF token on authentication.
        CsrfToken fresh = csrfRepo.generateToken(request);
        csrfRepo.saveToken(fresh, request, response);
        return new SessionResponse(true, fresh.getToken(), new UserDto(String.valueOf(p.userId()), p.username(), adminAccess.isAdmin(p.userId())));
    }
}
