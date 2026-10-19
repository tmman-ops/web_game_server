package com.fourbanners.server.world;

import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import com.fourbanners.server.auth.GamePrincipal;

@RestController
public class CityArmyController {
    private final CityArmyService armies;
    public CityArmyController(CityArmyService armies) { this.armies = armies; }
    public record Position(Integer x, Integer y) { }
    public record Destination(String cityId) { }
    public record Disband(String landId) { }

    @GetMapping("/api/cities/{cityId}/battlefield")
    CityArmyService.Battlefield city(@PathVariable String cityId) { return armies.city(cityId); }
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
    @PostMapping("/api/armies/{id}/attack")
    List<CityArmy> attack(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Destination body) {
        return armies.attack(p.userId(), id, body.cityId());
    }
    @PostMapping("/api/armies/{id}/disband")
    List<CityArmy> disband(@AuthenticationPrincipal GamePrincipal p, @PathVariable String id, @RequestBody Disband body) {
        return armies.disband(p.userId(), id, body.landId());
    }
}
