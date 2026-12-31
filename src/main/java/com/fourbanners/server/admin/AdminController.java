package com.fourbanners.server.admin;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.world.CityArmyService;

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
    private final JdbcTemplate jdbc;
    private final com.fourbanners.server.battle.BattleService battles;
    private final com.fourbanners.server.alliance.AllianceService alliances;
    private final com.fourbanners.server.world.CountryRelationService relations;
    @org.springframework.beans.factory.annotation.Value("${game.ai.scheduler-enabled:true}")
    private boolean aiSchedulerEnabled;

    public AdminController(AdminAccess access, BalanceService balances, JdbcTemplate jdbc, com.fourbanners.server.battle.BattleService battles,
                           com.fourbanners.server.alliance.AllianceService alliances,
                           com.fourbanners.server.world.CountryRelationService relations) {
        this.access = access;
        this.balances = balances;
        this.jdbc = jdbc;
        this.battles = battles;
        this.alliances = alliances;
        this.relations = relations;
    }

    public record RelationUpdate(String countryA, String countryB, int score) { }

    @GetMapping("/api/admin/relations")
    Map<String, Object> relations(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        return Map.of("relations", relations.allPairs());
    }

    @PostMapping("/api/admin/relations")
    com.fourbanners.server.world.CountryRelationService.RelationDto updateRelation(
            @AuthenticationPrincipal GamePrincipal p, @RequestBody RelationUpdate body) {
        requireAdmin(p);
        if (body == null) throw ApiException.badRequest("MALFORMED_REQUEST", "A JSON request body is required.");
        return relations.setScore(body.countryA(), body.countryB(), body.score());
    }

    @GetMapping("/api/admin/alliances")
    Map<String,Object> alliances(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        return Map.of("alliances",alliances.all(),"activities",alliances.recentActivities(100));
    }

    @GetMapping("/api/admin/alliances/{id}")
    com.fourbanners.server.alliance.AllianceService.Detail alliance(@AuthenticationPrincipal GamePrincipal p,@PathVariable long id) {
        requireAdmin(p);
        return alliances.adminDetail(id);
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


    @PostMapping("/api/admin/cities/{cityId}/battle")
    Map<String, Object> triggerBattle(@AuthenticationPrincipal GamePrincipal p, @PathVariable String cityId) {
        requireAdmin(p);
        battles.startIfNeeded(cityId);
        return Map.of("status", "triggered", "cityId", cityId);
    }
    
    @PostMapping("/api/admin/reassign-army")
    Map<String, Object> reassignArmy(@AuthenticationPrincipal GamePrincipal p, @RequestBody Map<String, Object> body) {
        requireAdmin(p);
        throw ApiException.conflict("REASSIGNMENT_DISABLED",
                "Armies cannot be reassigned independently of their soldiers, leader and country.");
    }
    @GetMapping("/api/admin/ai/status")
    Map<String, Object> aiStatus(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        var bots = jdbc.queryForList("""
            SELECT u.username, b.personality, b.next_decision_at, b.created_at
            FROM ai_bot b JOIN game_user u ON u.id = b.user_id
            ORDER BY b.next_decision_at
            """);
        var recent = jdbc.queryForList("""
            SELECT u.username, d.due_at, d.decided_at, d.status, 
                   d.plan->>'reason' as reason,
                   d.plan->'actions' as actions_json
            FROM ai_decision d JOIN game_user u ON u.id = d.bot_user_id
            ORDER BY d.decided_at DESC NULLS LAST LIMIT 10
            """);
            // Convert PGobject actions to string for the frontend
            for (var row : recent) {
                Object aj = row.get("actions_json");
                if (aj != null) row.put("actions", aj.toString());
            }
        return Map.of("bots", bots, "recentDecisions", recent, "schedulerEnabled", aiSchedulerEnabled);
    }


    @GetMapping("/api/admin/players/detail")
    List<Map<String, Object>> playerDetails(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        return jdbc.query("""
            SELECT u.username, u.is_bot, ps.country_id, ps.state::text as state_json,
                   (SELECT jsonb_agg(a.state)::text FROM army a WHERE a.user_id = u.id) as armies_json
            FROM player_state ps
            JOIN game_user u ON u.id = ps.user_id
            ORDER BY u.username
            """, (rs, i) -> {
                Map<String, Object> m = new java.util.HashMap<>();
                m.put("username", rs.getString("username"));
                m.put("bot", rs.getBoolean("is_bot"));
                m.put("countryId", rs.getString("country_id"));
                String stateJson = rs.getString("state_json");
                try {
                    m.put("state", new com.fasterxml.jackson.databind.ObjectMapper().readValue(stateJson, Map.class));
                } catch (Exception e) {
                    m.put("state", Map.of("raw", stateJson));
                }
                String armiesJson = rs.getString("armies_json");
                if (armiesJson != null) {
                    try {
                        m.put("armies", new com.fasterxml.jackson.databind.ObjectMapper().readValue(armiesJson, java.util.List.class));
                    } catch (Exception e) {
                        m.put("armies", java.util.List.of());
                    }
                } else {
                    m.put("armies", java.util.List.of());
                }
                return m;
            });
    }

}
