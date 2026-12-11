package com.fourbanners.server.world;

import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.fourbanners.server.battle.BattleService;
import com.fourbanners.server.auth.GamePrincipal;

@RestController
public class CityArmyController {
    private final CityArmyService armies;
    private final BattleService battles;
    private final CityDefenseService defenses;
    public CityArmyController(CityArmyService armies, BattleService battles, CityDefenseService defenses) { this.armies = armies; this.battles = battles; this.defenses=defenses; }
    public record Donation(java.math.BigDecimal amount) { }
    @GetMapping("/api/cities/{cityId}/defense")
    CityDefenseService.Status defense(@PathVariable String cityId) { return defenses.status(cityId); }
    @PostMapping("/api/cities/{cityId}/donations")
    CityDefenseService.Status donate(@AuthenticationPrincipal GamePrincipal p,@PathVariable String cityId,@RequestBody Donation body) {
        if(body.amount()==null)throw com.fourbanners.server.api.ApiException.badRequest("INVALID_DONATION","Enter a whole donation amount.");
        long amount;
        try {amount=body.amount().longValueExact();}
        catch(ArithmeticException e){throw com.fourbanners.server.api.ApiException.badRequest("INVALID_DONATION","Enter a whole donation amount.");}
        return defenses.donate(p.userId(),cityId,amount);
    }
    public record Position(Integer x, Integer y) { }
    public record Destination(String cityId) { }
    public record Disband(String landId) { }

    @PostMapping("/api/armies/{id}/supplies")
    List<CityArmy> supplies(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id,
                           @RequestBody CityArmyService.Supplies body) {
        return armies.supplies(p.userId(), id, body);
    }

    @PostMapping("/api/armies/attack-plan")
    CityArmyService.AttackPlan plan(@AuthenticationPrincipal GamePrincipal p, @RequestBody CityArmyService.AttackRequest body) {
        return armies.planAttack(p.userId(),body,false);
    }
    @PostMapping("/api/armies/attack-batch")
    CityArmyService.AttackPlan batch(@AuthenticationPrincipal GamePrincipal p, @RequestBody CityArmyService.AttackRequest body) {
        return armies.planAttack(p.userId(),body,true);
    }

    @GetMapping("/api/cities/{cityId}/battlefield")
    CityArmyService.Battlefield city(@AuthenticationPrincipal GamePrincipal p,@PathVariable String cityId) { return armies.cityForViewer(cityId,p==null?null:p.userId()); }
    @GetMapping("/api/armies")
    List<CityArmy> own(@AuthenticationPrincipal GamePrincipal p) { return armies.own(p.userId()); }
    @PostMapping("/api/armies")
    List<CityArmy> form(@AuthenticationPrincipal GamePrincipal p, @RequestBody CityArmyService.Formation body) {
        return armies.form(p.userId(), body);
    }
    @PostMapping("/api/armies/{id}/position")
    List<CityArmy> move(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Position body) {
        return armies.move(p.userId(), id, body.x(), body.y());
    }
    @PostMapping("/api/armies/{id}/march")
    List<CityArmy> march(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Destination body) {
        return armies.march(p.userId(), id, body.cityId());
    }
    @GetMapping("/api/cities/{cityId}/battle/stream")
    SseEmitter stream(@PathVariable String cityId) { return battles.stream(cityId); }
    @GetMapping("/api/cities/{cityId}/battle")
    Map<String, BattleService.Snapshot> battle(@PathVariable String cityId) { return java.util.Collections.singletonMap("battle", battles.latest(cityId)); }
    @PostMapping("/api/cities/{cityId}/battle")
    Map<String, String> start(@PathVariable String cityId) { battles.startIfNeeded(cityId); return Map.of("status", "started"); }
    @PostMapping("/api/armies/{id}/attack")
    List<CityArmy> attack(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Destination body) {
        return armies.attack(p.userId(), id, body.cityId());
    }
    @PostMapping("/api/armies/{id}/disband")
    List<CityArmy> disband(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Disband body) {
        return armies.disband(p.userId(), id, body.landId());
    }

    public record FoodTransfer(String targetId,Double amount) { }
    @PostMapping("/api/armies/{id}/transfer-food")
    List<CityArmy> transferFood(@AuthenticationPrincipal GamePrincipal p,@PathVariable String id,@RequestBody FoodTransfer body) {
        if(body.targetId()==null||body.amount()==null)throw com.fourbanners.server.api.ApiException.badRequest("INVALID_TRANSFER","Choose an army and food amount.");
        return armies.transferFood(p.userId(),id,body.targetId(),body.amount());
    }
}
