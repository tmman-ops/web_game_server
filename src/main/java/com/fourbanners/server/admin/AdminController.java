package com.fourbanners.server.admin;

import java.io.IOException;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;

/**
 * Live balance administration. Authentication (401 for anonymous) and CSRF come from the
 * {@code /api/**} security rules; this controller adds the admin check (403 for non-admins).
 *
 * <p>{@code GET /api/admin/balance} returns {@code {revision, balance}}. {@code POST} takes the
 * same envelope, where {@code revision} is the revision the edit was based on (optimistic lock,
 * 409 {@code STALE_REVISION} when outdated) and {@code balance} is the complete balance (strictly
 * parsed and validated, 400 {@code INVALID_BALANCE}); it returns the newly published envelope.
 */
@RestController
public class AdminController {

    public record BalanceEnvelope(long revision, Balance balance) {
    }

    private static final Set<String> ENVELOPE_FIELDS = Set.of("revision", "balance");

    private final AdminAccess access;
    private final BalanceService balances;

    public AdminController(AdminAccess access, BalanceService balances) {
        this.access = access;
        this.balances = balances;
    }

    @GetMapping("/api/admin/balance")
    BalanceEnvelope get(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        BalanceService.Snapshot s = balances.snapshot();
        return new BalanceEnvelope(s.revision(), s.balance());
    }

    @PostMapping(value = "/api/admin/balance", consumes = MediaType.APPLICATION_JSON_VALUE)
    BalanceEnvelope publish(@AuthenticationPrincipal GamePrincipal p, @RequestBody(required = false) String body) {
        requireAdmin(p);
        if (body == null || body.isBlank()) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "A JSON request body is required.");
        }
        JsonNode root;
        try {
            root = BalanceService.STRICT.readTree(body);
        } catch (IOException e) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "The request body is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "Send {\"revision\": n, \"balance\": {...}}.");
        }
        for (var it = root.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!ENVELOPE_FIELDS.contains(f)) {
                throw ApiException.badRequest("MALFORMED_REQUEST", "Unknown field '" + f + "'.");
            }
        }
        JsonNode rev = root.get("revision");
        if (rev == null || !rev.isIntegralNumber() || !rev.canConvertToLong() || rev.asLong() < 1) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "revision must be the positive integer revision you edited.");
        }
        Balance next = BalanceService.parseStrict(root.get("balance"));
        BalanceService.Snapshot s = balances.publish(next, rev.asLong(), p.userId());
        return new BalanceEnvelope(s.revision(), s.balance());
    }

    private void requireAdmin(GamePrincipal p) {
        if (p == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to access this resource.");
        }
        if (!access.isAdmin(p.userId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not allowed to do that.");
        }
    }
}
