package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;
import com.fourbanners.server.world.CountryRelationService;

class CountryRelationTest extends IntegrationTestBase {
    @Autowired CountryRelationService relations;

    @Test
    void recordsBattleAndCapturePenaltiesAndComputesStancesAndAdminAccess() {
        relations.resetAll();
        assertThat(relations.rawScore("azure", "vermilion")).isZero();
        assertThat(CountryRelationService.stance(0)).isEqualTo("NEUTRAL");

        relations.recordBattle("azure", "vermilion", false);
        assertThat(relations.rawScore("azure", "vermilion")).isEqualTo(-15);
        assertThat(relations.rawScore("vermilion", "azure")).isEqualTo(-15);

        relations.recordBattle("vermilion", "azure", true);
        assertThat(relations.rawScore("azure", "vermilion")).isEqualTo(-55);
        assertThat(CountryRelationService.stance(-55)).isEqualTo("HOSTILE");
        assertThat(CountryRelationService.attackBar(-55)).isEqualTo(1.20);

        relations.recordBattle("azure", "vermilion", false);
        assertThat(relations.rawScore("azure", "vermilion")).isEqualTo(-70);
        assertThat(CountryRelationService.stance(-70)).isEqualTo("WAR");
        assertThat(CountryRelationService.attackBar(-70)).isEqualTo(1.05);

        int effective = relations.effectiveScore("white", "azure", Map.of("azure", 12, "white", 4, "vermilion", 5, "black", 5));
        assertThat(effective).isEqualTo(-20); // frontrunner penalty

        var ordinary = player("reluser");
        assertThat(new ApiClient(port).get("/api/admin/relations").status()).isEqualTo(401);
        assertThat(ordinary.get("/api/admin/relations").status()).isEqualTo(403);

        long id = ordinary.get("/api/me").body().at("/player/id").asLong();
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?", id);
        var list = ordinary.get("/api/admin/relations");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().path("relations")).hasSize(6); // 4 countries -> 6 pairs

        var updated = ordinary.post("/api/admin/relations", Map.of("countryA", "azure", "countryB", "black", "score", 30));
        assertThat(updated.status()).isEqualTo(200);
        assertThat(updated.body().path("stance").asText()).isEqualTo("FRIENDLY");
        assertThat(relations.rawScore("azure", "black")).isEqualTo(30);
        relations.resetAll();
    }
}
