package com.fourbanners.server.world;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fourbanners.server.api.ApiException;

/**
 * Tracks symmetric country-to-country diplomatic scores in [-100, +100], driven solely by
 * public war events (battles and captures) and public city counts. Never reads private state.
 */
@Service
public class CountryRelationService {
    public static final int BATTLE_PENALTY = -15;
    public static final int CAPTURE_PENALTY = -25;
    public static final int FRONTRUNNER_PRESSURE = -20;
    public static final int WEAK_TARGET_PRESSURE = -15;

    public record RelationDto(String countryA, String countryB, int score, String stance, String updatedAt) { }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public CountryRelationService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public static String stance(int score) {
        if (score <= -60) return "WAR";
        if (score <= -20) return "HOSTILE";
        if (score >= 20) return "FRIENDLY";
        return "NEUTRAL";
    }

    /** Attack strength multiplier derived from effective relationship score. */
    public static double attackBar(int effectiveScore) {
        return switch (stance(effectiveScore)) {
            case "WAR" -> 1.05;
            case "HOSTILE" -> 1.20;
            case "FRIENDLY" -> 1.65;
            default -> 1.35;
        };
    }

    private record Pair(String a, String b) {
        String key() { return a + "\0" + b; }
    }

    private static Pair canonical(String country1, String country2) {
        return country1.compareTo(country2) < 0 ? new Pair(country1, country2) : new Pair(country2, country1);
    }

    private static boolean isPlayableCountryPair(String country1, String country2) {
        return country1 != null && country2 != null && !country1.equals(country2)
                && !"neutral".equals(country1) && !"neutral".equals(country2);
    }

    public int rawScore(String country1, String country2) {
        if (!isPlayableCountryPair(country1, country2)) {
            return 0;
        }
        Pair p = canonical(country1, country2);
        var rows = jdbc.queryForList(
                "SELECT score FROM country_relation WHERE country_a = ? AND country_b = ?",
                Integer.class, p.a(), p.b());
        return rows.isEmpty() ? 0 : rows.getFirst();
    }

    /** Loads all persisted pair scores in a single query (at most 6 rows for 4 countries). */
    public Map<String, Integer> rawScoresSnapshot() {
        Map<String, Integer> scores = new HashMap<>();
        jdbc.query("SELECT country_a, country_b, score FROM country_relation", rs -> {
            scores.put(rs.getString(1) + "\0" + rs.getString(2), rs.getInt(3));
        });
        return scores;
    }

    /** Effective score incorporating public strategic pressure from city counts. */
    public int effectiveScore(String viewerCountry, String targetCountry, Map<String, Integer> cityCounts) {
        return effectiveScore(viewerCountry, targetCountry, cityCounts, null);
    }

    /**
     * Effective score using a pre-loaded {@link #rawScoresSnapshot()} map so callers iterating
     * over many target cities execute zero database queries per city.
     */
    public int effectiveScore(String viewerCountry, String targetCountry,
                              Map<String, Integer> cityCounts, Map<String, Integer> rawScores) {
        if (!isPlayableCountryPair(viewerCountry, targetCountry)) {
            return 0;
        }
        int score = rawScores == null
                ? rawScore(viewerCountry, targetCountry)
                : rawScores.getOrDefault(canonical(viewerCountry, targetCountry).key(), 0);
        int targetCities = cityCounts.getOrDefault(targetCountry, 0);
        int viewerCities = cityCounts.getOrDefault(viewerCountry, 0);
        int maxCities = cityCounts.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (targetCities == maxCities && targetCities - viewerCities >= 5) {
            score += FRONTRUNNER_PRESSURE;
        }
        if (targetCities > 0 && targetCities <= 4) {
            score += WEAK_TARGET_PRESSURE;
        }
        return Math.max(-100, Math.min(100, score));
    }

    /** Records a finished country-vs-country battle (and optional capture) in the current transaction. */
    public void recordBattle(String defenderCountry, String attackerCountry, boolean captured) {
        if (!isPlayableCountryPair(defenderCountry, attackerCountry)) {
            return;
        }
        int delta = BATTLE_PENALTY + (captured ? CAPTURE_PENALTY : 0);
        adjustDelta(defenderCountry, attackerCountry, delta);
    }

    public void adjustDelta(String country1, String country2, int delta) {
        if (!isPlayableCountryPair(country1, country2)) return;
        Integer valid = jdbc.queryForObject("SELECT count(*) FROM country WHERE id IN (?, ?)", Integer.class, country1, country2);
        if (valid == null || valid != 2) return;
        Pair p = canonical(country1, country2);
        Timestamp now = Timestamp.from(clock.instant());
        int initial = Math.max(-100, Math.min(100, delta));
        jdbc.update("INSERT INTO country_relation (country_a, country_b, score, updated_at) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (country_a, country_b) DO UPDATE SET "
                        + "score = GREATEST(-100, LEAST(100, country_relation.score + ?)), updated_at = ?",
                p.a(), p.b(), initial, now, delta, now);
    }

    public RelationDto setScore(String country1, String country2, int score) {
        if (country1 == null || country2 == null || country1.equals(country2)) {
            throw ApiException.badRequest("INVALID_RELATION", "Choose two distinct countries.");
        }
        if (score < -100 || score > 100) {
            throw ApiException.badRequest("INVALID_SCORE", "Relation score must be between -100 and 100.");
        }
        List<String> valid = jdbc.queryForList("SELECT id FROM country WHERE id IN (?, ?)", String.class, country1, country2);
        if (valid.size() != 2) {
            throw ApiException.notFound("COUNTRY_NOT_FOUND", "Country not found.");
        }
        Pair p = canonical(country1, country2);
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO country_relation (country_a, country_b, score, updated_at) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (country_a, country_b) DO UPDATE SET score = EXCLUDED.score, updated_at = EXCLUDED.updated_at",
                p.a(), p.b(), score, now);
        return new RelationDto(p.a(), p.b(), score, stance(score), now.toInstant().toString());
    }

    /** Returns every pair of countries with its persisted score (defaulting to 0 / NEUTRAL). */
    public List<RelationDto> allPairs() {
        List<String> countries = jdbc.queryForList("SELECT id FROM country ORDER BY id", String.class);
        Map<String, RelationDto> stored = new HashMap<>();
        jdbc.query("SELECT country_a, country_b, score, updated_at FROM country_relation", rs -> {
            String a = rs.getString(1);
            String b = rs.getString(2);
            int score = rs.getInt(3);
            stored.put(a + "\0" + b, new RelationDto(a, b, score, stance(score), rs.getTimestamp(4).toInstant().toString()));
        });
        List<RelationDto> result = new ArrayList<>();
        for (int i = 0; i < countries.size(); i++) {
            for (int j = i + 1; j < countries.size(); j++) {
                String a = countries.get(i);
                String b = countries.get(j);
                result.add(stored.getOrDefault(a + "\0" + b, new RelationDto(a, b, 0, stance(0), null)));
            }
        }
        return result;
    }

    public void resetAll() {
        jdbc.update("DELETE FROM country_relation");
    }
}
