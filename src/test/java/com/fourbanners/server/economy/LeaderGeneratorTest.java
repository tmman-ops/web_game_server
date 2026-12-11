package com.fourbanners.server.economy;

import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.HashSet;
import java.util.Random;
import static org.assertj.core.api.Assertions.assertThat;

class LeaderGeneratorTest {
    @Test
    void historicalNamesAreOnlyUsedForAAndBAndAllowDuplicates() throws Exception {
        var names = HistoricalLeaderNames.NAMES;
        assertThat(names).hasSize(150);
        assertThat(names.stream().map(HistoricalLeaderNames.Name::chinese).distinct()).hasSize(150);
        var balance = BalanceService.STRICT.readValue(getClass().getResourceAsStream("/balance-default.json"), Balance.class);
        for (String rarity : Balance.RARITIES) {
            balance.rarityWeights().replaceAll((key, value) -> key.equals(rarity) ? 1.0 : 0.0);
            var random = new Random(42);
            var drawn = new HashSet<String>();
            for (int i = 0; i < 151; i++) {
                var leader = LeaderGenerator.roll(balance, random, Instant.EPOCH, "home");
                assertThat(leader.rarity).isEqualTo(rarity);
                boolean historical = names.contains(new HistoricalLeaderNames.Name(leader.name, leader.nameZh));
                assertThat(historical).isEqualTo(rarity.equals("A") || rarity.equals("B"));
                drawn.add(leader.nameZh);
            }
            if (rarity.equals("A") || rarity.equals("B")) assertThat(drawn.size()).isLessThan(151);
        }
    }
}
