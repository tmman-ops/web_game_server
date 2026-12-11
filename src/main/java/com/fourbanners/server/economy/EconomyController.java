package com.fourbanners.server.economy;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.auth.GamePrincipal;

@RestController
public class EconomyController {

    public record CityRequest(String cityId) {
    }

    public record BuildRequest(Integer slot, String type) {
    }

    public record TrainRequest(String type, Integer tier, Integer count) {
    }

    public record InventRequest(String type, Integer tier) {
    }

    public record TransferRequest(String targetLandId, Integer wood, Integer iron, Integer food) {
    }

    private final EconomyService economy;

    public EconomyController(EconomyService economy) {
        this.economy = economy;
    }

    @GetMapping("/api/me")
    MeResponse me(@AuthenticationPrincipal GamePrincipal p) {
        return economy.me(p.userId());
    }

    @PostMapping("/api/lands")
    MeResponse establish(@AuthenticationPrincipal GamePrincipal p, @RequestBody(required = false) CityRequest body) {
        return economy.establishLand(p.userId(), require(body).cityId());
    }

    @PostMapping("/api/lands/{landId}/build")
    MeResponse build(@AuthenticationPrincipal GamePrincipal p, @PathVariable String landId,
                     @RequestBody(required = false) BuildRequest body) {
        BuildRequest b = require(body);
        return economy.build(p.userId(), landId, b.slot(), b.type());
    }

    @PostMapping("/api/leaders/recruit")
    MeResponse recruit(@AuthenticationPrincipal GamePrincipal p, @RequestBody(required = false) CityRequest body) {
        return economy.recruit(p.userId(), require(body).cityId());
    }

    @PostMapping("/api/leaders/{id}/dismiss")
    MeResponse dismiss(@AuthenticationPrincipal GamePrincipal p,@PathVariable String id) {
        return economy.dismissLeader(p.userId(),id);
    }

    @PostMapping("/api/lands/{id}/abandon")
    MeResponse abandon(@AuthenticationPrincipal GamePrincipal p,@PathVariable String id) {
        return economy.abandonLand(p.userId(),id);
    }

    @PostMapping("/api/lands/{landId}/train")
    MeResponse train(@AuthenticationPrincipal GamePrincipal p, @PathVariable String landId,
                     @RequestBody(required = false) TrainRequest body) {
        TrainRequest t = require(body);
        return economy.train(p.userId(), landId, t.type(), t.tier(), t.count());
    }

    @PostMapping("/api/lands/{landId}/invent")
    MeResponse invent(@AuthenticationPrincipal GamePrincipal p, @PathVariable String landId,
                      @RequestBody(required = false) InventRequest body) {
        InventRequest r = require(body);
        return economy.invent(p.userId(), landId, r.type(), r.tier());
    }

    @PostMapping("/api/lands/{landId}/transfer")
    MeResponse transfer(@AuthenticationPrincipal GamePrincipal p, @PathVariable String landId,
                        @RequestBody(required = false) TransferRequest body) {
        TransferRequest t = require(body);
        return economy.transfer(p.userId(), landId, t.targetLandId(), t.wood(), t.iron(), t.food());
    }

    private static <T> T require(T body) {
        if (body == null) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "A JSON request body is required.");
        }
        return body;
    }
}
