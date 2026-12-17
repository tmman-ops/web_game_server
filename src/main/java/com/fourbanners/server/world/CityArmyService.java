package com.fourbanners.server.world;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.PlayerState;
import com.fourbanners.server.economy.PlayerStateStore;
import com.fourbanners.server.economy.Production;
import com.fourbanners.server.economy.UnitType;

/** Idle city formations. Live hostile marches/conquest are deliberately not simulated here. */
@Service
public class CityArmyService {
    static final int GRID_SIZE = 20;
    static final int GRID_LAST = GRID_SIZE - 1;
    static final int GRID_CENTER = GRID_SIZE / 2;
    public record Gate(String id, String label, int x, int y) { }
    public record Battlefield(String cityId, int size, String mode, List<Gate> gates, List<CityArmy> armies, double foodPerSoldier) { }
    public record Formation(String landId, String leaderId, String type, List<CityArmy.Slot> slots,
                            Long food, Integer x, Integer y) { }
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final WorldService world;
    private final BalanceService balances;
    private final PlayerStateStore players;
    private final Clock clock;
    private final CityDefenseService defenses;

    public CityArmyService(JdbcTemplate jdbc, ObjectMapper mapper, WorldService world, BalanceService balances,
                           PlayerStateStore players, Clock clock, CityDefenseService defenses) {
        this.defenses = defenses;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.world = world;
        this.balances = balances;
        this.players = players;
        this.clock = clock;
    }

    @Transactional
    public Battlefield cityForViewer(String cityId,Long userId) {
        Battlefield field=city(cityId);
        String country=userId==null?null:jdbc.queryForObject("SELECT country_id FROM player_state WHERE user_id=?",String.class,userId);
        String owner=requireCity(cityId).countryId();
        if(owner!=null && !owner.equals(country) && !field.mode().equals("BATTLE")) {
            for(CityArmy a:field.armies()) {
                a.strengthHidden=true;a.slots=List.of();a.food=0;a.attack=0;a.speed=0;a.leadership=0;a.foodDepleted=false;
            }
        }
        return field;
    }

    @Transactional
    public Battlefield city(String cityId) {
        lockCommands();
        WorldService.CityDto city = requireCity(cityId);
        List<CityArmy> armies = new ArrayList<>();
        if (city.countryId() == null) {
            // A deterministic candidate also makes concurrent first visits harmless.
            jdbc.update("INSERT INTO city_garrison(city_id, armies) VALUES (?, ?::jsonb) ON CONFLICT DO NOTHING",
                    cityId, write(generate(city)));
            String json = jdbc.queryForObject("SELECT armies::text FROM city_garrison WHERE city_id = ?", String.class, cityId);
            try {
                armies.addAll(mapper.readValue(json, new TypeReference<List<CityArmy>>() { }));
            } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        }
        if (city.countryId() != null) armies.addAll(defenses.garrison(cityId));
        Instant now = clock.instant();
        for (CityArmy a : jdbc.query("SELECT state::text FROM army WHERE city_id = ? OR state->>'destinationCityId' = ? ORDER BY id",
                (rs, i) -> read(rs.getString(1)), cityId, cityId)) {
            arrive(a, now);
            if (a.cityId.equals(cityId) && (a.destinationCityId == null || now.isBefore(a.departsAt))) armies.add(a);
        }
        armies.sort(java.util.Comparator.comparing((CityArmy a) -> a.stationedAt == null ? Instant.EPOCH : a.stationedAt)
                .thenComparing(a -> a.id));
        return new Battlefield(cityId, GRID_SIZE, inBattle(cityId) ? "BATTLE" : "PEACE", gates(city), armies,
                new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier);
    }

    @Transactional
    public List<CityArmy> own(long userId) {
        lockCommands();
        List<CityArmy> armies = projectedOwn(userId);
        armies.forEach(a -> arrive(a, clock.instant()));
        return armies;
    }

    /** Detached projection for planning; reading a dry run must not settle live arrivals. */
    public List<CityArmy> projectedOwn(long userId) {
        List<CityArmy> armies = jdbc.query("SELECT state::text FROM army WHERE user_id = ? ORDER BY id",
                (rs, i) -> read(rs.getString(1)), userId);
        return armies;
    }

    /** Same visible army information as the city screen, without creating garrisons or settling travel. */
    public List<CityArmy> visibleAt(String cityId) {
        var city=requireCity(cityId);
        List<CityArmy> result=new ArrayList<>(jdbc.query("SELECT state::text FROM army WHERE city_id=? AND (state->>'destinationCityId' IS NULL OR (state->>'departsAt')::timestamptz > ?)",
                (rs,i)->read(rs.getString(1)),cityId,java.sql.Timestamp.from(clock.instant())));
        if(city.countryId()==null) {
            var saved=jdbc.queryForList("SELECT armies::text FROM city_garrison WHERE city_id=?",String.class,cityId);
            if(saved.isEmpty())result.addAll(generate(city));
            else try {result.addAll(mapper.readValue(saved.getFirst(),new TypeReference<List<CityArmy>>(){}));}
            catch(JsonProcessingException e){throw new IllegalStateException(e);}
        } else result.addAll(defenses.projectedGarrison(cityId));
        return result;
    }

    /** Internal coordinator command. Up to one scheduler tick of lateness preserves a shared arrival instant. */
    @Transactional
    public void dispatchAt(long userId,String id,String targetCity,Instant departure) {
        Balance b=balances.current();
        if(departure.isBefore(clock.instant().minusSeconds(3)) || departure.isAfter(clock.instant()))
            throw ApiException.conflict("DEADLINE_MISSED","The coordinated departure is not due or was missed.");
        mutateOnly(userId,id,a->{
            requireAdmission(targetCity,a.countryId);
            if(world.routes().stream().noneMatch(r->(r.from().equals(a.cityId)&&r.to().equals(targetCity))||(r.to().equals(a.cityId)&&r.from().equals(targetCity))))
                throw ApiException.badRequest("NO_ROUTE","Choose a connected city.");
            WorldService.CityDto dest = world.staticCity(targetCity);
            if (dest == null) throw ApiException.notFound("CITY_NOT_FOUND", "City not found.");
            Gate gate=gates(dest).stream().filter(g->g.id().equals(a.cityId)).findFirst().orElseThrow();
            a.destinationCityId=targetCity;a.targetX=gate.x();a.targetY=gate.y();a.departsAt=departure;
            a.arrivesAt=departure.plusSeconds(b.rules().travelSecondsPerRoute().get(a.type));
        });
    }

    public record DispatchCommand(long userId, String armyId, String targetCity, Instant departure) { }

    /** Batched equivalent of {@link #dispatchAt}: validates and dispatches many armies in a few SQL round-trips. */
    @Transactional
    public java.util.Map<String, String> dispatchBatch(List<DispatchCommand> commands) {
        java.util.Map<String, String> failures = new java.util.HashMap<>();
        if (commands == null || commands.isEmpty()) return failures;
        Balance b = balances.current();
        lockCommands();
        Instant now = clock.instant();
        var travelTimes = b.rules().travelSecondsPerRoute();
        java.util.Map<String, String[]> runningBattles = new java.util.HashMap<>();
        jdbc.query("SELECT city_id, checkpoint->>'defenderCountryId' AS def, checkpoint->>'attackerCountryId' AS att "
                + "FROM battle WHERE status='RUNNING'",
                rs -> {
                    runningBattles.put(rs.getString(1), new String[]{rs.getString(2), rs.getString(3)});
                });
        List<DispatchCommand> validIds = new ArrayList<>(commands.size());
        for (DispatchCommand cmd : commands) {
            if (cmd.departure().isBefore(now.minusSeconds(3)) || cmd.departure().isAfter(now)) {
                failures.put(cmd.armyId(), "The coordinated departure is not due or was missed.");
                continue;
            }
            try {
                UUID.fromString(cmd.armyId());
                validIds.add(cmd);
            } catch (IllegalArgumentException e) {
                failures.put(cmd.armyId(), "Army not found.");
            }
        }
        if (validIds.isEmpty()) return failures;
        java.util.Map<String, CityArmy> loaded = new java.util.HashMap<>(validIds.size() * 2);
        java.util.Map<String, Long> owners = new java.util.HashMap<>(validIds.size() * 2);
        String placeholders = String.join(",", java.util.Collections.nCopies(validIds.size(), "?::uuid"));
        Object[] args = validIds.stream().map(DispatchCommand::armyId).toArray();
        jdbc.query("SELECT id::text, user_id, state::text FROM army WHERE id IN (" + placeholders + ") ORDER BY id FOR UPDATE",
                rs -> {
                    String id = rs.getString(1);
                    owners.put(id, rs.getLong(2));
                    CityArmy a = read(rs.getString(3));
                    arrive(a, now);
                    loaded.put(id, a);
                }, args);
        HashSet<String> routeEdges = new HashSet<>();
        for (var r : world.routes()) {
            routeEdges.add(r.from() + "\0" + r.to());
            routeEdges.add(r.to() + "\0" + r.from());
        }
        java.util.Map<String, List<Gate>> gateCache = new java.util.HashMap<>();
        List<Object[]> updates = new ArrayList<>(validIds.size());
        for (DispatchCommand cmd : validIds) {
            CityArmy a = loaded.get(cmd.armyId());
            if (a == null || !Long.valueOf(cmd.userId()).equals(owners.get(cmd.armyId()))) {
                failures.put(cmd.armyId(), "Army not found.");
                continue;
            }
            if (a.arrivesAt != null) {
                failures.put(cmd.armyId(), "Wait for this army to arrive first.");
                continue;
            }
            if (runningBattles.containsKey(a.cityId)) {
                failures.put(cmd.armyId(), "An army in combat cannot move or disband.");
                continue;
            }
            String[] targetSides = runningBattles.get(cmd.targetCity());
            if (targetSides != null && !a.countryId.equals(targetSides[0]) && !a.countryId.equals(targetSides[1])) {
                failures.put(cmd.armyId(), "Two other countries are already fighting here.");
                continue;
            }
            if (!routeEdges.contains(a.cityId + "\0" + cmd.targetCity())) {
                failures.put(cmd.armyId(), "Choose a connected city.");
                continue;
            }
            WorldService.CityDto dest = world.staticCity(cmd.targetCity());
            if (dest == null) {
                failures.put(cmd.armyId(), "City not found.");
                continue;
            }
            List<Gate> destGates = gateCache.computeIfAbsent(cmd.targetCity(), k -> gates(dest));
            Gate gate = destGates.stream().filter(g -> g.id().equals(a.cityId)).findFirst().orElse(null);
            if (gate == null) {
                failures.put(cmd.armyId(), "Choose a connected city.");
                continue;
            }
            a.destinationCityId = cmd.targetCity();
            a.targetX = gate.x();
            a.targetY = gate.y();
            a.departsAt = cmd.departure();
            a.arrivesAt = cmd.departure().plusSeconds(travelTimes.get(a.type));
            updates.add(new Object[]{a.cityId, write(a), cmd.armyId()});
        }
        if (!updates.isEmpty()) {
            jdbc.batchUpdate("UPDATE army SET city_id = ?, state = ?::jsonb WHERE id = ?::uuid", updates);
        }
        return failures;
    }

    /** Public movement metadata only; troop composition, food and leader statistics are omitted by AI snapshots. */
    public List<CityArmy> publicMovements() {
        Instant now = clock.instant();
        return jdbc.query("SELECT state::text FROM army WHERE state->>'arrivesAt' IS NOT NULL ORDER BY id",
                (rs, i) -> read(rs.getString(1))).stream()
                .filter(a -> a.arrivesAt != null && now.isBefore(a.arrivesAt))
                .toList();
    }

    @Transactional
    public List<CityArmy> form(long userId, Formation f) {
        Balance b = balances.current(); // Lock order: balance, player, army.
        lockCommands();
        PlayerStateStore.Locked p = requirePlayer(userId);
        Instant now = clock.instant();
        PlayerState s = p.state();
        Production.settle(s, b, world.multipliers(), now);
        if (f == null || UnitType.parse(f.type()) == null || f.slots() == null || f.slots().isEmpty() || f.slots().size() > 5
                || f.food() == null || f.food() < 0 || f.food() > 1_000_000_000L) {
            throw ApiException.badRequest("INVALID_FORMATION", "Choose a troop type, food and up to five slots.");
        }
        position(f.x(), f.y());
        PlayerState.Land land = ownLand(s, f.landId());
        friendly(p.countryId(), land.cityId);
        PlayerState.Leader leader = s.leaders.stream().filter(l -> l.id.equals(f.leaderId())).findFirst()
                .orElseThrow(() -> ApiException.badRequest("INVALID_LEADER", "Choose one of your recruited leaders."));
        if (jdbc.queryForObject("SELECT count(*) FROM army WHERE user_id = ? AND leader_id = ?", Integer.class,
                userId, leader.id) > 0) throw ApiException.conflict("LEADER_BUSY", "This leader already commands an army.");
        long total = 0;
        long[] needed = new long[5];
        List<CityArmy.Slot> slots = new ArrayList<>();
        for (CityArmy.Slot slot : f.slots()) {
            if (slot == null || slot.tier() < 1 || slot.tier() > 4 || slot.count() < 0 || slot.count() > 100_000) {
                throw ApiException.badRequest("INVALID_FORMATION", "Each slot needs a tier 1–4 and nonnegative soldier count.");
            }
            total += slot.count();
            needed[slot.tier()] += slot.count();
            slots.add(slot);
        }
        if (total == 0 || total > (long) leader.leadership * 20) {
            throw ApiException.conflict("LEADERSHIP_LIMIT", "Choose soldiers within this leader's capacity.");
        }
        if (land.food + 1e-6 < f.food()) throw ApiException.conflict("INSUFFICIENT_RESOURCES", "Not enough food.");
        for (int tier = 1; tier <= 4; tier++) {
            final int t = tier;
            PlayerState.SoldierStack stock = land.soldiers.stream()
                    .filter(v -> v.type.equals(f.type()) && v.tier == t).findFirst().orElse(null);
            if (needed[t] > (stock == null ? 0 : stock.count)) {
                throw ApiException.conflict("INSUFFICIENT_SOLDIERS", "Train enough soldiers on this land first.");
            }
            if (stock != null) stock.count -= needed[t];
        }
        land.soldiers.removeIf(v -> v.count == 0);
        land.food = Math.max(0, land.food - f.food());
        CityArmy a = new CityArmy();
        a.id = UUID.randomUUID().toString();
        a.ownerId = Long.toString(userId); a.leaderId = leader.id; a.name = leader.name;
        a.nameZh = leader.nameZh;
        a.leaderRarity = leader.rarity;
        a.countryId = p.countryId(); a.color = color(p.countryId()); a.cityId = land.cityId;
        a.type = f.type(); a.x = f.x(); a.y = f.y(); a.food = f.food(); a.slots = slots;
        a.attack = leader.attack; a.speed = leader.speed; a.leadership = leader.leadership;
        a.stationedAt = now;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                a.id, userId, a.leaderId, a.cityId, write(a));
        players.save(userId, s);
        return own(userId);
    }

    @Transactional
    public List<CityArmy> move(long userId, String id, Integer x, Integer y) {
        position(x, y);
        return mutate(userId, id, a -> {
            friendly(a.countryId, a.cityId);
            int distance = Math.abs(a.x - x) + Math.abs(a.y - y);
            a.targetX = x; a.targetY = y; a.departsAt = clock.instant();
            a.arrivesAt = a.departsAt.plusMillis(distance * 500L);
        });
    }

    @Transactional
    public List<CityArmy> march(long userId, String id, String targetCity) {
        Balance b = balances.current();
        return mutate(userId, id, a -> {
            friendly(a.countryId, targetCity);
            requireAdmission(targetCity, a.countryId);
            if (world.world().routes().stream().noneMatch(r -> (r.from().equals(a.cityId) && r.to().equals(targetCity))
                    || (r.to().equals(a.cityId) && r.from().equals(targetCity)))) {
                throw ApiException.badRequest("NO_ROUTE", "Choose a directly connected friendly city.");
            }
            a.destinationCityId = targetCity;
            Gate gate = gates(requireCity(targetCity)).stream().filter(g -> g.id().equals(a.cityId)).findFirst().orElseThrow();
            a.targetX = gate.x(); a.targetY = gate.y();
            a.departsAt = clock.instant();
            a.arrivesAt = a.departsAt.plusSeconds(b.rules().travelSecondsPerRoute().get(a.type));
        });
    }


    public record AttackRequest(List<String> armyIds, String cityId) { }
    public record Departure(String armyId, Instant departsAt, Instant arrivesAt) { }
    public record AttackPlan(List<Departure> departures, Instant arrivesAt) { }

    @Transactional
    public AttackPlan planAttack(long userId, AttackRequest request, boolean execute) {
        lockCommands();
        if (request.armyIds()==null || request.armyIds().isEmpty() || request.armyIds().size()>100
                || request.armyIds().stream().anyMatch(java.util.Objects::isNull)
                || new HashSet<>(request.armyIds()).size()!=request.armyIds().size())
            throw ApiException.badRequest("INVALID_ARMIES","Choose 1 to 100 distinct armies.");
        requireCity(request.cityId());
        var selected=new ArrayList<CityArmy>();
        var routes=new java.util.HashMap<String,List<String>>();
        long longest=0;
        var map=world.world();
        var times=balances.current().rules().travelSecondsPerRoute();
        for (String id:request.armyIds()) {
            CityArmy a=lockArmy(userId,id); idle(a); friendly(a.countryId,a.cityId);
            requireAdmission(request.cityId(),a.countryId);
            var route=marchRoute(map,a.cityId,request.cityId(),a.countryId);
            if(route.size()<2) throw ApiException.badRequest("NO_ROUTE","No route through peaceful friendly cities to the destination.");
            routes.put(a.id,route);
            selected.add(a); longest=Math.max(longest,(long)(route.size()-1)*times.get(a.type));
        }
        Instant arrival=clock.instant().plusSeconds(longest);
        var departures=new ArrayList<Departure>();
        for (CityArmy a:selected) {
            var route=routes.get(a.id);
            Instant departure=arrival.minusSeconds((long)(route.size()-1)*times.get(a.type));
            departures.add(new Departure(a.id,departure,arrival));
            if (execute) {
                Gate gate=gates(requireCity(route.get(1))).stream().filter(g->g.id().equals(a.cityId)).findFirst().orElseThrow();
                a.destinationCityId=request.cityId();a.targetX=gate.x();a.targetY=gate.y();
                a.departsAt=departure;a.arrivesAt=arrival;
                if(route.size()>2) {
                    a.marchRoute=new ArrayList<>(route.subList(1,route.size()));
                    a.marchSecondsPerHop=times.get(a.type);a.nextHopAt=departure.plusSeconds(a.marchSecondsPerHop);
                }
                saveArmy(a);
            }
        }
        return new AttackPlan(departures,arrival);
    }

    private List<String> marchRoute(WorldService.WorldDto map,String from,String to,String country) {
        var allowed=new HashSet<String>();
        map.cities().stream().filter(c->country.equals(c.countryId())&&!c.battleActive()).forEach(c->allowed.add(c.id()));
        var previous=new java.util.HashMap<String,String>();
        var queue=new java.util.ArrayDeque<String>();queue.add(from);previous.put(from,null);
        while(!queue.isEmpty()) {
            String current=queue.remove();if(current.equals(to))break;
            for(var r:map.routes()) {
                String next=r.from().equals(current)?r.to():r.to().equals(current)?r.from():null;
                if(next!=null&&!previous.containsKey(next)&&(next.equals(to)||allowed.contains(next))) {
                    previous.put(next,current);queue.add(next);
                }
            }
        }
        if(!previous.containsKey(to))return List.of();
        var route=new ArrayList<String>();for(String c=to;c!=null;c=previous.get(c))route.add(c);
        java.util.Collections.reverse(route);return route;
    }

    /** Allow a march to a non-friendly city. Battle resolution is not simulated here. */
    @Transactional
    public List<CityArmy> attack(long userId, String id, String targetCity) {
        Balance b = balances.current();
        return mutate(userId, id, a -> {
            requireAdmission(targetCity, a.countryId);
            if (world.world().routes().stream().noneMatch(r -> (r.from().equals(a.cityId) && r.to().equals(targetCity))
                    || (r.to().equals(a.cityId) && r.from().equals(targetCity)))) {
                throw ApiException.badRequest("NO_ROUTE", "Choose a directly connected city.");
            }
            a.destinationCityId = targetCity;
            Gate gate = gates(requireCity(targetCity)).stream().filter(g -> g.id().equals(a.cityId)).findFirst().orElseThrow();
            a.targetX = gate.x(); a.targetY = gate.y();
            a.departsAt = clock.instant();
            a.arrivesAt = a.departsAt.plusSeconds(b.rules().travelSecondsPerRoute().getOrDefault(a.type, 120));
        });
    }
    public record Supplies(String landId, List<CityArmy.Slot> slots, Double food) { }

    @Transactional
    public List<CityArmy> transferFood(long userId,String sourceId,String targetId,double amount) {
        if(sourceId.equals(targetId)||!Double.isFinite(amount)||amount<=0||amount>1_000_000_000)
            throw ApiException.badRequest("INVALID_TRANSFER","Choose two different armies and a positive food amount.");
        balances.current();
        lockCommands();
        var player=requirePlayer(userId);
        var source=lockArmy(userId,sourceId);
        var target=lockArmy(userId,targetId);
        idle(source);idle(target);
        friendly(player.countryId(),source.cityId);
        if(!source.cityId.equals(target.cityId))throw ApiException.conflict("WRONG_CITY","Both armies must be in the same friendly city.");
        if(source.food<amount||target.food+amount>1_000_000_000)
            throw ApiException.conflict("INSUFFICIENT_FOOD","Check available food and the receiving army's capacity.");
        source.food-=amount;target.food+=amount;
        source.foodDepleted=source.food<=0;target.foodDepleted=target.food<=0;
        saveArmy(source);saveArmy(target);
        return own(userId);
    }

    /** Exchange only this owner's local reserves with a stationary, non-combat army. */
    @Transactional
    public List<CityArmy> supplies(long userId, String id, Supplies request) {
        Balance b = balances.current();
        lockCommands();
        PlayerStateStore.Locked p = requirePlayer(userId);
        CityArmy a = lockArmy(userId, id);
        idle(a);
        friendly(p.countryId(), a.cityId);
        if (request == null || request.slots() == null || request.slots().size() != 5
                || request.food() == null || !Double.isFinite(request.food())
                || request.food() < 0 || request.food() > 1_000_000_000L) {
            throw ApiException.badRequest("INVALID_FORMATION", "Choose five slots and a nonnegative food amount.");
        }
        Production.settle(p.state(), b, world.multipliers(), clock.instant());
        PlayerState.Land land = ownLand(p.state(), request.landId());
        if (!land.cityId.equals(a.cityId)) throw ApiException.badRequest("WRONG_CITY", "Use your land in this city.");
        long[] delta = new long[5];
        long total = 0;
        for (CityArmy.Slot slot : request.slots()) {
            if (slot == null || slot.tier() < 1 || slot.tier() > 4 || slot.count() < 0 || slot.count() > 100_000)
                throw ApiException.badRequest("INVALID_FORMATION", "Each slot needs a tier 1–4 and nonnegative soldier count.");
            delta[slot.tier()] += slot.count();
            total += slot.count();
        }
        if (total == 0 || total > (long) a.leadership * 20)
            throw ApiException.conflict("LEADERSHIP_LIMIT", "Choose soldiers within this leader's capacity.");
        for (CityArmy.Slot slot : a.slots) delta[slot.tier()] -= slot.count();
        double remainingFood = land.food + a.food - request.food();
        if (remainingFood < -1e-6) throw ApiException.conflict("INSUFFICIENT_RESOURCES", "Not enough food.");
        if (remainingFood > Production.capacity(land, b) + 1e-6)
            throw ApiException.conflict("STORAGE_FULL", "Make room for the returned food first.");
        for (int tier = 1; tier <= 4; tier++) {
            final int t = tier;
            PlayerState.SoldierStack stock = land.soldiers.stream()
                    .filter(v -> v.type.equals(a.type) && v.tier == t).findFirst().orElse(null);
            long remaining = (stock == null ? 0 : stock.count) - delta[t];
            if (remaining < 0) throw ApiException.conflict("INSUFFICIENT_SOLDIERS", "Not enough soldiers in this city.");
            if (stock != null) stock.count = remaining;
            else if (remaining > 0) land.soldiers.add(new PlayerState.SoldierStack(a.type, t, remaining));
        }
        land.soldiers.removeIf(v -> v.count == 0);
        land.food = Math.max(0, remainingFood);
        a.food = request.food();
        a.foodDepleted = a.food <= 0;
        a.slots = new ArrayList<>(request.slots());
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid", write(a), a.id);
        players.save(userId, p.state());
        return own(userId);
    }

    @Transactional
    public List<CityArmy> disband(long userId, String id, String landId) {
        Balance b = balances.current();
        lockCommands();
        PlayerStateStore.Locked p = requirePlayer(userId);
        CityArmy a = lockArmy(userId, id);
        idle(a);
        Production.settle(p.state(), b, world.multipliers(), clock.instant());
        PlayerState.Land land = ownLand(p.state(), landId);
        if (!land.cityId.equals(a.cityId)) throw ApiException.badRequest("WRONG_CITY", "Return soldiers to an owned land in this city.");
        if (land.food + a.food > Production.capacity(land, b)) throw ApiException.conflict("STORAGE_FULL", "Make room for the army's food first.");
        land.food += a.food;
        for (CityArmy.Slot slot : a.slots) {
            PlayerState.SoldierStack stock = land.soldiers.stream().filter(v -> v.type.equals(a.type) && v.tier == slot.tier())
                    .findFirst().orElse(null);
            if (stock == null) land.soldiers.add(new PlayerState.SoldierStack(a.type, slot.tier(), slot.count()));
            else stock.count += slot.count();
        }
        jdbc.update("DELETE FROM army WHERE id = ?::uuid AND user_id = ?", id, userId);
        players.save(userId, p.state());
        return own(userId);
    }

    private List<CityArmy> mutate(long userId, String id, Consumer<CityArmy> command) {
        mutateOnly(userId, id, command);
        return own(userId);
    }

    private void mutateOnly(long userId, String id, Consumer<CityArmy> command) {
        lockCommands();
        CityArmy a = lockArmy(userId, id);
        idle(a);
        command.accept(a);
        jdbc.update("UPDATE army SET city_id = ?, state = ?::jsonb WHERE id = ?::uuid", a.cityId, write(a), id);
    }

    private CityArmy lockArmy(long userId, String id) {
        try { UUID.fromString(id); } catch (IllegalArgumentException e) { throw ApiException.notFound("ARMY_NOT_FOUND", "Army not found."); }
        List<CityArmy> rows = jdbc.query("SELECT state::text FROM army WHERE id = ?::uuid AND user_id = ? FOR UPDATE",
                (rs, i) -> read(rs.getString(1)), id, userId);
        if (rows.isEmpty()) throw ApiException.notFound("ARMY_NOT_FOUND", "Army not found.");
        CityArmy a = rows.get(0); arrive(a, clock.instant()); return a;
    }

    private void idle(CityArmy a) {
        if (a.arrivesAt != null) throw ApiException.conflict("ARMY_MOVING", "Wait for this army to arrive first.");
        if (inBattle(a.cityId)) throw ApiException.conflict("ARMY_IN_BATTLE", "An army in combat cannot move or disband.");
    }

    /** Serialize army commands with battle checkpoints; caller must hold a transaction. */
    public void lockCommands() {
        balances.current(); // Keep the same lock order as economy/balance publication.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(1178752084)::text", String.class);
    }

    public boolean inBattle(String cityId) {
        return jdbc.queryForObject("SELECT count(*) FROM battle WHERE city_id=? AND status='RUNNING'", Integer.class, cityId) > 0;
    }

    private boolean admitted(String cityId, String country) {
        return jdbc.queryForObject("SELECT count(*) FROM battle WHERE city_id=? AND status='RUNNING' "
                + "AND checkpoint->>'defenderCountryId' <> ? AND checkpoint->>'attackerCountryId' <> ?",
                Integer.class, cityId, country, country) == 0;
    }
    private void requireAdmission(String cityId, String country) {
        if (!admitted(cityId, country)) throw ApiException.conflict("BATTLE_FULL", "Two other countries are already fighting here.");
    }

    /** Fast lock-free check using the moving-army partial index before acquiring the command lock. */
    public boolean hasDueArrivals() {
        var now = java.sql.Timestamp.from(clock.instant());
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM army WHERE state->>'arrivesAt' IS NOT NULL "
                        + "AND ((state->>'arrivesAt')::timestamptz <= ? "
                        + "OR (state->>'nextHopAt' IS NOT NULL AND (state->>'nextHopAt')::timestamptz <= ?)))",
                Boolean.class, now, now));
    }

    /** The scheduler settles travel even if no player is watching. */
    @Transactional
    public void settleArrivals() {
        lockCommands();
        Instant now = clock.instant();
        var ts = java.sql.Timestamp.from(now);
        jdbc.query("SELECT state::text FROM army WHERE state->>'arrivesAt' IS NOT NULL "
                        + "AND ((state->>'arrivesAt')::timestamptz <= ? "
                        + "OR (state->>'nextHopAt' IS NOT NULL AND (state->>'nextHopAt')::timestamptz <= ?)) "
                        + "ORDER BY state->>'arrivesAt', id",
                (rs, i) -> read(rs.getString(1)), ts, ts).forEach(a -> arrive(a, now));
    }

    private void arrive(CityArmy a, Instant now) {
        if (a.arrivesAt == null) return;
        while(a.nextHopAt!=null && !now.isBefore(a.nextHopAt)) {
            String next=a.marchRoute.getFirst();
            if(!admitted(next,a.countryId)) {
                a.marchRoute.clear();a.nextHopAt=null;
                a.destinationCityId=a.cityId;a.targetX=a.x;a.targetY=a.y;
                a.departsAt=now;a.arrivesAt=now.plusSeconds(a.marchSecondsPerHop);saveArmy(a);return;
            }
            a.cityId=next;a.x=a.targetX;a.y=a.targetY;a.stationedAt=a.nextHopAt;
            a.marchRoute.removeFirst();
            if(a.marchRoute.isEmpty() || !a.countryId.equals(requireCity(next).countryId()) || inBattle(next)
                    || (a.marchRoute.size()>1 && (!a.countryId.equals(requireCity(a.marchRoute.getFirst()).countryId()) || inBattle(a.marchRoute.getFirst())))) {
                a.marchRoute.clear();a.nextHopAt=null;
                a.arrivesAt=null;a.departsAt=null;a.destinationCityId=null;a.targetX=null;a.targetY=null;
                saveArmy(a);return;
            }
            Gate gate=gates(requireCity(a.marchRoute.getFirst())).stream().filter(g->g.id().equals(a.cityId)).findFirst().orElseThrow();
            a.targetX=gate.x();a.targetY=gate.y();a.departsAt=a.nextHopAt;
            a.nextHopAt=a.nextHopAt.plusSeconds(a.marchSecondsPerHop);
            saveArmy(a);
        }
        if (!now.isBefore(a.arrivesAt)) {
            String dest = a.destinationCityId;
            if (dest != null && !admitted(dest, a.countryId)) {
                long seconds = Math.max(1, java.time.Duration.between(a.departsAt, a.arrivesAt).toSeconds());
                a.destinationCityId = a.cityId; a.targetX = a.x; a.targetY = a.y;
                a.departsAt = now; a.arrivesAt = now.plusSeconds(seconds);
                saveArmy(a); return;
            }
            if (dest != null) { a.cityId = dest; a.stationedAt = a.arrivesAt; }
            a.x = a.targetX; a.y = a.targetY;
            a.arrivesAt = null; a.departsAt = null; a.destinationCityId = null; a.targetX = null; a.targetY = null;
            saveArmy(a);
        }
        // During local repositioning, the persisted start and target are sufficient for clients to animate.
    }

    public void saveArmy(CityArmy a) {
        jdbc.update("UPDATE army SET city_id=?,state=?::jsonb WHERE id=?::uuid", a.cityId, write(a), a.id);
    }

    public void saveArmies(List<CityArmy> armies) {
        if (armies.isEmpty()) return;
        List<Object[]> args = new ArrayList<>(armies.size());
        for (CityArmy a : armies) args.add(new Object[]{a.cityId, write(a), a.id});
        jdbc.batchUpdate("UPDATE army SET city_id=?,state=?::jsonb WHERE id=?::uuid", args);
    }

    /** Snapshot current leader abilities on admission, never rewrite an active battle's stats. */
    public void refreshLeader(CityArmy a) {
        if(a.ownerId==null || a.leaderId==null)return;
        players.load(Long.parseLong(a.ownerId)).leaders.stream().filter(l->l.id.equals(a.leaderId)).findFirst().ifPresent(l->{
            a.attack=l.attack;a.speed=l.speed;a.leadership=l.leadership;
            a.name=l.name;a.nameZh=l.nameZh;a.leaderRarity=l.rarity;
        });
    }

    private PlayerStateStore.Locked requirePlayer(long userId) {
        PlayerStateStore.Locked p = players.lockAndLoad(userId);
        if (p == null) throw ApiException.notFound("PLAYER_NOT_FOUND", "Player not found.");
        return p;
    }

    private void position(Integer x, Integer y) {
        if (x == null || y == null || x < 0 || x > GRID_LAST || y < 0 || y > GRID_LAST) {
            throw ApiException.badRequest("INVALID_POSITION", "Choose coordinates from 0 to " + GRID_LAST + ".");
        }
    }

    private PlayerState.Land ownLand(PlayerState s, String id) {
        return s.lands.stream().filter(l -> l.id.equals(id)).findFirst()
                .orElseThrow(() -> ApiException.notFound("LAND_NOT_FOUND", "Choose one of your lands."));
    }

    private WorldService.CityDto requireCity(String id) {
        WorldService.CityDto city = world.city(id);
        if (city == null) throw ApiException.notFound("CITY_NOT_FOUND", "City not found.");
        return city;
    }

    private void friendly(String country, String cityId) {
        if (!country.equals(requireCity(cityId).countryId())) {
            throw ApiException.conflict("CITY_NOT_FRIENDLY", "Live hostile marches are not enabled. Use the isolated battle sandbox.");
        }
    }

    private String color(String country) {
        return world.world().countries().stream().filter(c -> c.id().equals(country)).findFirst().orElseThrow().color();
    }

    private List<Gate> gates(WorldService.CityDto city) {
        List<Gate> result = new ArrayList<>();
        HashSet<Integer> occupied = new HashSet<>();
        for (WorldService.RouteDto r : world.routes()) {
            String other = r.from().equals(city.id()) ? r.to() : r.to().equals(city.id()) ? r.from() : null;
            if (other == null) continue;
            WorldService.CityDto next = world.staticCity(other);
            if (next == null) next = requireCity(other);
            double dx = next.x() - city.x(), dy = next.y() - city.y();
            double scale = (GRID_SIZE - 1) / 2.0 / Math.max(Math.abs(dx), Math.abs(dy));
            int x = (int) Math.round((GRID_SIZE - 1) / 2.0 + dx * scale);
            int y = (int) Math.round((GRID_SIZE - 1) / 2.0 + dy * scale);
            // Reserve unique perimeter cells for routes sharing a direction.
            while (!occupied.add(y * GRID_SIZE + x)) {
                if (y == 0 && x < GRID_LAST) x++;
                else if (x == GRID_LAST && y < GRID_LAST) y++;
                else if (y == GRID_LAST && x > 0) x--;
                else y--;
            }
            result.add(new Gate(other, next.name(), x, y));
        }
        return result;
    }

    private List<CityArmy> generate(WorldService.CityDto city) {
        Random random = new Random(city.id().hashCode() * 31L + city.neutralSoldiers());
        HashSet<Integer> positions = new HashSet<>();
        positions.add(GRID_CENTER * GRID_SIZE + GRID_CENTER);
        List<CityArmy> result = new ArrayList<>();
        int tier = city.multiplier() >= 3 ? 3 : city.multiplier() >= 1.5 ? 2 : 1;
        int commandCount = tier == 3 ? 2500 : tier == 2 ? 1000 : 500;
        String[] types = {"INFANTRY", "CAVALRY", "ARCHER"};
        for (int i = 0; i < 11; i++) {
            CityArmy a = new CityArmy();
            a.id = city.id() + "-neutral-" + i; a.countryId = "neutral"; a.color = "#77736a";
            a.cityId = city.id(); a.classification = i < 10 ? "NORMAL" : "COMMAND";
            a.name = "Neutral " + a.classification + " " + (i + 1); a.type = types[i % 3];
            int count = i == 10 ? commandCount : (city.neutralSoldiers() - commandCount) / 10;
            int position;
            do {
                position = (2 + random.nextInt(GRID_SIZE - 4)) * GRID_SIZE + 2 + random.nextInt(GRID_SIZE - 4);
            } while (!positions.add(position));
            a.x = position % GRID_SIZE; a.y = position / GRID_SIZE;
            a.attack = a.speed = i == 10 ? 80 : 50;
            a.leadership = Math.max(50, (count + 19) / 20); a.food = count * 20L;
            a.slots.addAll(CityArmy.distribute(i == 10 ? tier + 1 : tier, count));
            result.add(a);
        }
        return result;
    }

    private String write(Object value) {
        try { return mapper.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private CityArmy read(String json) {
        try { return mapper.readValue(json, CityArmy.class); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
