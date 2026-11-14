package com.fourbanners.server.battle;

import java.util.List;
import com.fourbanners.server.world.CityArmy;
import org.springframework.web.bind.annotation.*;

/** Stateless sandbox. No persistence or live-service dependency, even for supplied real IDs. */
@RestController
@RequestMapping("/api/simulation")
public class SimulationController {
    public record Setup(List<CityArmy> armies, BattleEngine.Settings settings) { }
    @PostMapping("/create")
    public BattleEngine.State create(@RequestBody Setup setup) {
        limit(setup.armies() == null ? 0 : setup.armies().size());
        return BattleEngine.create(setup.armies(), setup.settings());
    }
    @PostMapping("/step")
    public BattleEngine.Step step(@RequestBody BattleEngine.State state) {
        BattleEngine.validate(state);
        limit(state.armies.size()+state.pending.size());
        state.log.clear();
        return BattleEngine.step(state);
    }
    private void limit(int count) {
        if (count>100) throw com.fourbanners.server.api.ApiException.badRequest("SIMULATION_LIMIT", "A simulation supports up to 100 armies.");
    }
}
