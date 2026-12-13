package com.fourbanners.server.world;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fourbanners.server.config.GameProperties;

/**
 * Seeds the world into PostgreSQL exactly once (guarded by a transaction-scoped advisory lock)
 * and serves the static map from memory. City ownership is static in the economy alpha.
 */
@Service
public class WorldService {

    private static final Logger log = LoggerFactory.getLogger(WorldService.class);
    private static final long SEED_LOCK = 0x46424E52L; // "FBNR"

    public record SeasonDto(String id, String name, String startsAt, String endsAt, String status) {
    }

    public record CountryDto(String id, String name, String nameZh, String color, int cityCount, int playerCount) {
    }

    public record CityDto(String id, String name, String nameZh, int x, int y, String countryId, double multiplier,
                          boolean initial, int neutralSoldiers, boolean battleActive) {
        public CityDto(String id, String name, String nameZh, int x, int y, String countryId, double multiplier,
                       boolean initial, int neutralSoldiers) {
            this(id,name,nameZh,x,y,countryId,multiplier,initial,neutralSoldiers,false);
        }
    }

    public record RouteDto(String from, String to) {
    }

    public record PopulationDto(long human, long ai) {
    }

    public record WorldDto(SeasonDto season, List<CountryDto> countries, List<CityDto> cities, List<RouteDto> routes,
                           PopulationDto population) {
    }

    private record CountryRow(String id, String name, String nameZh, String color) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final GameProperties props;

    private SeasonDto season;
    private List<CountryRow> countries;
    private List<CityDto> cities;
    private List<RouteDto> routes;
    private Map<String, CityDto> cityById;
    private Map<String, Double> multipliers;

    public WorldService(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock, GameProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
        this.props = props;
        seedIfEmpty();
        expandWorld();
        rebalanceWorld();
        load();
    }

    private void seedIfEmpty() {
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, SEED_LOCK);
            Integer existing = jdbc.queryForObject("SELECT count(*) FROM world_meta", Integer.class);
            if (existing != null && existing > 0) {
                return;
            }
            long seed = props.worldSeed() == null || props.worldSeed().isBlank()
                    ? new SecureRandom().nextLong()
                    : Long.parseLong(props.worldSeed().trim());
            WorldGenerator.World world = WorldGenerator.generate(seed);
            Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            jdbc.update("INSERT INTO world_meta (id, seed, season_id, season_name, starts_at, ends_at, status) "
                            + "VALUES (1, ?, ?, ?, ?, ?, ?)",
                    seed, "season-1", "Season 1 — Economy Alpha", Timestamp.from(now),
                    Timestamp.from(now.plus(Duration.ofDays(30))), "ECONOMY_ALPHA");
            int order = 0;
            for (WorldGenerator.Country c : world.countries()) {
                jdbc.update("INSERT INTO country (id, name, name_zh, color, sort_order) VALUES (?, ?, ?, ?, ?)",
                        c.id(), c.name(), c.nameZh(), c.color(), order++);
            }
            List<Object[]> cityArgs = new ArrayList<>();
            order = 0;
            for (WorldGenerator.City c : world.cities()) {
                cityArgs.add(new Object[] {c.id(), c.name(), c.nameZh(), c.x(), c.y(), c.countryId(), c.multiplier(),
                        c.initial(), c.neutralSoldiers(), order++});
            }
            jdbc.batchUpdate("INSERT INTO city (id, name, name_zh, x, y, country_id, multiplier, initial, "
                    + "neutral_soldiers, sort_order) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", cityArgs);
            List<Object[]> routeArgs = new ArrayList<>();
            for (WorldGenerator.Route r : world.routes()) {
                routeArgs.add(new Object[] {r.from(), r.to()});
            }
            jdbc.batchUpdate("INSERT INTO route (from_city, to_city) VALUES (?, ?)", routeArgs);
            log.info("Seeded world: {} cities, {} routes (seed {})", world.cities().size(), world.routes().size(), seed);
        });
    }

    private void expandWorld() {
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, SEED_LOCK);
            if (jdbc.queryForObject("SELECT map_revision FROM world_meta WHERE id=1", Integer.class) >= 2) return;
            long seed = jdbc.queryForObject("SELECT seed FROM world_meta WHERE id=1", Long.class);
            var oldCities = jdbc.query("SELECT id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers FROM city ORDER BY sort_order",
                    (r,i) -> new WorldGenerator.City(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getInt(5),
                            r.getString(6),r.getDouble(7),r.getBoolean(8),r.getInt(9)));
            var oldRoutes = jdbc.query("SELECT from_city,to_city FROM route ORDER BY from_city,to_city",
                    (r,i) -> new WorldGenerator.Route(r.getString(1),r.getString(2)));
            var expanded = WorldGenerator.expand(new WorldGenerator.World(WorldGenerator.COUNTRIES,oldCities,oldRoutes),seed);
            int order = jdbc.queryForObject("SELECT max(sort_order)+1 FROM city",Integer.class);
            for (var c : expanded.cities().subList(oldCities.size(),expanded.cities().size())) {
                jdbc.update("INSERT INTO city(id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers,sort_order) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        c.id(),c.name(),c.nameZh(),c.x(),c.y(),c.countryId(),c.multiplier(),c.initial(),c.neutralSoldiers(),order++);
            }
            for (var r : expanded.routes()) jdbc.update("INSERT INTO route(from_city,to_city) VALUES (?,?) ON CONFLICT DO NOTHING",r.from(),r.to());
            jdbc.update("UPDATE world_meta SET map_revision=2 WHERE id=1");
            log.info("Expanded world to {} cities and {} routes",expanded.cities().size(),expanded.routes().size());
        });
    }

    private void rebalanceWorld() {
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, SEED_LOCK);
            int revision=jdbc.queryForObject("SELECT map_revision FROM world_meta WHERE id=1",Integer.class);
            if (revision>=4) return;
            long seed=jdbc.queryForObject("SELECT seed FROM world_meta WHERE id=1",Long.class);
            var cities=jdbc.query("SELECT id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers FROM city ORDER BY sort_order",
                    (r,i)->new WorldGenerator.City(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getInt(5),r.getString(6),r.getDouble(7),r.getBoolean(8),r.getInt(9)));
            var roads=jdbc.query("SELECT from_city,to_city FROM route ORDER BY from_city,to_city",(r,i)->new WorldGenerator.Route(r.getString(1),r.getString(2)));
            var updated=WorldGenerator.rebalance(new WorldGenerator.World(WorldGenerator.COUNTRIES,cities,roads),seed,revision>=3);
            for (var c:updated.cities()) {
                jdbc.update("UPDATE city SET multiplier=?,neutral_soldiers=? WHERE id=?",c.multiplier(),c.neutralSoldiers(),c.id());
            }
            // Travel already in progress retains its arrival deadline; new marches use the new corridors.
            for (var r:roads) if (!updated.routes().contains(r)) jdbc.update("DELETE FROM route WHERE from_city=? AND to_city=?",r.from(),r.to());
            jdbc.update("DELETE FROM city_garrison g USING city c WHERE g.city_id=c.id AND c.country_id IS NULL AND NOT EXISTS (SELECT 1 FROM battle b WHERE b.city_id=c.id AND b.status='RUNNING')");
            jdbc.update("UPDATE world_meta SET map_revision=4 WHERE id=1");
            log.info("Applied equal regional map: 102 circle, 32 triangle, 16 square cities; {} roads",updated.routes().size());
        });
    }

    public void load() {
        season = jdbc.queryForObject("SELECT season_id, season_name, starts_at, ends_at, status FROM world_meta WHERE id = 1",
                (rs, i) -> new SeasonDto(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant().toString(),
                        rs.getTimestamp(4).toInstant().toString(), rs.getString(5)));
        countries = jdbc.query("SELECT id, name, name_zh, color FROM country ORDER BY sort_order",
                (rs, i) -> new CountryRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
        cities = jdbc.query("SELECT id, name, name_zh, x, y, country_id, multiplier, initial, neutral_soldiers "
                        + "FROM city ORDER BY sort_order",
                (rs, i) -> new CityDto(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5),
                        rs.getString(6), rs.getDouble(7), rs.getBoolean(8), rs.getInt(9)));
        routes = jdbc.query("SELECT from_city, to_city FROM route ORDER BY from_city, to_city",
                (rs, i) -> new RouteDto(rs.getString(1), rs.getString(2)));
        Map<String, CityDto> byId = new LinkedHashMap<>();
        Map<String, Double> mult = new HashMap<>();
        for (CityDto c : cities) {
            byId.put(c.id(), c);
            mult.put(c.id(), c.multiplier());
        }
        cityById = Collections.unmodifiableMap(byId);
        multipliers = Collections.unmodifiableMap(mult);
        cities = List.copyOf(cities);
        routes = List.copyOf(routes);
    }

    public CityDto city(String id) {
        if (id == null || !cityById.containsKey(id)) return null;
        return jdbc.queryForObject("SELECT id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers,"
                + "EXISTS(SELECT 1 FROM battle b WHERE b.city_id=city.id AND b.status='RUNNING') FROM city WHERE id=?",
                (rs,i) -> new CityDto(rs.getString(1),rs.getString(2),rs.getString(3),rs.getInt(4),rs.getInt(5),
                        rs.getString(6),rs.getDouble(7),rs.getBoolean(8),rs.getInt(9),rs.getBoolean(10)),id);
    }

    public Map<String, Double> multipliers() {
        return multipliers;
    }

    public List<RouteDto> routes() {
        return routes;
    }

    public CityDto staticCity(String id) {
        return id == null ? null : cityById.get(id);
    }

    public WorldDto world() {
        List<CityDto> cities = jdbc.query("SELECT id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers, "
                + "EXISTS(SELECT 1 FROM battle b WHERE b.city_id=city.id AND b.status='RUNNING') FROM city ORDER BY sort_order",
                (rs,i) -> new CityDto(rs.getString(1),rs.getString(2),rs.getString(3),rs.getInt(4),rs.getInt(5),
                        rs.getString(6),rs.getDouble(7),rs.getBoolean(8),rs.getInt(9),rs.getBoolean(10)));
        Map<String, Integer> players = new HashMap<>();
        jdbc.query("SELECT country_id, count(*) FROM player_state GROUP BY country_id",
                rs -> {
                    players.put(rs.getString(1), rs.getInt(2));
                });
        Map<String, Integer> cityCounts = new HashMap<>();
        for (CityDto c : cities) {
            if (c.countryId() != null) {
                cityCounts.merge(c.countryId(), 1, Integer::sum);
            }
        }
        List<CountryDto> countryDtos = new ArrayList<>();
        long humans = jdbc.queryForObject("SELECT count(*) FROM player_state p JOIN game_user u ON u.id=p.user_id WHERE NOT u.is_bot",
                Long.class);
        for (CountryRow c : countries) {
            int pc = players.getOrDefault(c.id(), 0);
            countryDtos.add(new CountryDto(c.id(), c.name(), c.nameZh(), c.color(), cityCounts.getOrDefault(c.id(), 0), pc));
        }
        long bots = jdbc.queryForObject("SELECT count(*) FROM player_state p JOIN game_user u ON u.id=p.user_id WHERE u.is_bot",
                Long.class);
        return new WorldDto(season, countryDtos, cities, routes, new PopulationDto(humans, bots));
    }
}
