package com.fourbanners.server.economy;

import java.time.Instant;
import java.util.UUID;
import java.util.random.RandomGenerator;

import com.fourbanners.server.balance.Balance;

/** Rolls a leader: rarity by configured weight, stats and growth within the rarity profile. */
final class LeaderGenerator {

    private static final String[][] SURNAMES = {
            {"Zhao", "趙"}, {"Qian", "錢"}, {"Sun", "孫"}, {"Li", "李"}, {"Zhou", "周"}, {"Wu", "吳"},
            {"Zheng", "鄭"}, {"Wang", "王"}, {"Feng", "馮"}, {"Chen", "陳"}, {"Han", "韓"}, {"Yang", "楊"}};
    private static final String[][] GIVEN = {
            {"Wei", "偉"}, {"Ming", "明"}, {"Hao", "浩"}, {"Jun", "俊"}, {"Lan", "蘭"}, {"Feng", "鋒"},
            {"Yun", "雲"}, {"Tao", "濤"}, {"Rui", "睿"}, {"Xin", "欣"}, {"Long", "龍"}, {"Hua", "華"},
            {"Jie", "傑"}, {"Ning", "寧"}, {"Bo", "博"}, {"Qing", "青"}};

    private LeaderGenerator() {
    }

    static PlayerState.Leader roll(Balance balance, RandomGenerator rnd, Instant now, String cityId) {
        double total = 0;
        for (String r : Balance.RARITIES) {
            total += balance.rarityWeights().get(r);
        }
        double pick = rnd.nextDouble() * total;
        String rarity = Balance.RARITIES.getLast();
        for (String r : Balance.RARITIES) {
            double w = balance.rarityWeights().get(r);
            if (w > 0 && pick < w) {
                rarity = r;
                break;
            }
            pick -= w;
        }
        Balance.LeaderProfile p = balance.leaderProfiles().get(rarity);
        String[] s = SURNAMES[rnd.nextInt(SURNAMES.length)];
        String[] g = GIVEN[rnd.nextInt(GIVEN.length)];
        PlayerState.Leader l = new PlayerState.Leader();
        l.id = UUID.randomUUID().toString();
        l.name = s[0] + " " + g[0];
        l.nameZh = s[1] + g[1];
        l.rarity = rarity;
        if (HistoricalLeaderNames.applies(rarity)) {
            var name = HistoricalLeaderNames.NAMES.get(rnd.nextInt(HistoricalLeaderNames.NAMES.size()));
            l.name = name.english();
            l.nameZh = name.chinese();
        }
        l.level = 1;
        l.attack = stat(rnd, p);
        l.speed = stat(rnd, p);
        l.leadership = stat(rnd, p);
        l.attackGrowth = growth(rnd, p);
        l.speedGrowth = growth(rnd, p);
        l.leadershipGrowth = growth(rnd, p);
        l.recruitedAt = now;
        l.recruitedInCityId = cityId;
        return l;
    }

    private static int stat(RandomGenerator rnd, Balance.LeaderProfile p) {
        return p.statMin() + rnd.nextInt(p.statMax() - p.statMin() + 1);
    }

    private static double growth(RandomGenerator rnd, Balance.LeaderProfile p) {
        double v = p.growthMin() + rnd.nextDouble() * (p.growthMax() - p.growthMin());
        return Math.round(v * 10) / 10.0;
    }
}
