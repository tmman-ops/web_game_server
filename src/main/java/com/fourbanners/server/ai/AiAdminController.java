package com.fourbanners.server.ai;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fourbanners.server.admin.AdminAccess;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.auth.GamePrincipal;

/** Explicit admin controls; no startup initializer and no scheduled worker. */
@RestController
public class AiAdminController {
    public record RunRequest(boolean execute) { }
    public record PopulationRequest(int targetCount, String countryId) { }
    private final AdminAccess access;
    private final AiPilotService pilot;

    public AiAdminController(AdminAccess access, AiPilotService pilot) {
        this.access = access; this.pilot = pilot;
    }

    @PostMapping("/api/admin/ai/initialize")
    AiPilotService.InitResult initialize(@AuthenticationPrincipal GamePrincipal p) {
        requireAdmin(p);
        return pilot.initializePopulation(32);
    }

    @PostMapping("/api/admin/ai/run-due")
    AiPilotService.RunResult runDue(@AuthenticationPrincipal GamePrincipal p, @RequestBody RunRequest request) {
        requireAdmin(p);
        return pilot.runDue(request != null && request.execute());
    }

    @PostMapping("/api/admin/ai/population")
    AiPilotService.InitResult population(@AuthenticationPrincipal GamePrincipal p, @RequestBody PopulationRequest request) {
        requireAdmin(p);
        return pilot.initializePopulation(request.targetCount(), request.countryId());
    }

    private void requireAdmin(GamePrincipal p) {
        if (p == null) throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to access this resource.");
        if (!access.isAdmin(p.userId())) throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not allowed to do that.");
    }
}
