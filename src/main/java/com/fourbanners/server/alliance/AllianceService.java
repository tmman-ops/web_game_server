package com.fourbanners.server.alliance;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.world.*;

/** Country-scoped membership and advisory objectives. No human army is commanded here. */
@Service
public class AllianceService {
    public record Group(long id, String name, String countryId, long leaderId, long kills, int level, int capacity, int members, int minimumLevel, boolean inviteOnly) { }
    public record Recruitment(int minimumLevel, boolean inviteOnly) { }
    public record Invitation(long allianceId, long userId, String username) { }
    public record Member(long userId, String username, boolean bot, int armies, long soldiers, long reserves, long kills) {
        public int getLevel() { return com.fourbanners.server.economy.Progression.level(kills,com.fourbanners.server.economy.Progression.PLAYER_BASE); }
    }
    public record Order(long id, long allianceId, String kind, String cityId, Instant arriveAt, int priority, String status, String reason, Instant expiresAt) { }
    public record Response(long userId, String username, String status, String reason, int committed, int available, double score) { }
    public record Assignment(String armyId, long userId, String status, String reason) { }
    public record OrderDetail(Order order, List<Response> responses, List<Assignment> assignments) { }
    public record Activity(long allianceId, String allianceName, String countryId, int allianceLevel, Order order, List<Response> responses, List<Assignment> assignments) { }
    public record Detail(Group alliance, List<Member> members, Order order, List<Response> responses, List<Assignment> assignments, List<OrderDetail> orders) { }
    public record Request(String kind, String cityId, Instant arriveAt, int priority, Instant expiresAt) {
        public Request(String kind,String cityId,Instant arriveAt,int priority) { this(kind,cityId,arriveAt,priority,null); }
    }
    private final JdbcTemplate jdbc;
    private final CityArmyService armies;
    private final WorldService world;
    private final Clock clock;
    public AllianceService(JdbcTemplate jdbc, CityArmyService armies, WorldService world, Clock clock) {
        this.jdbc=jdbc; this.armies=armies; this.world=world; this.clock=clock;
    }
    public String country(long user) {
        var rows=jdbc.queryForList("SELECT country_id FROM player_state WHERE user_id=?",String.class,user);
        if(rows.isEmpty()) throw ApiException.notFound("PLAYER_NOT_FOUND","Player not found.");
        return rows.getFirst();
    }
    public Long membership(long user) {
        var rows=jdbc.queryForList("SELECT alliance_id FROM alliance_member WHERE user_id=?",Long.class,user);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public List<Group> list(long user) {
        return groups("WHERE a.country_id=?",country(user));
    }
    public List<Group> all() {
        return groups("").stream()
                .sorted(Comparator.comparingInt(Group::level).reversed()
                        .thenComparing(Comparator.comparingLong(Group::kills).reversed())
                        .thenComparingLong(Group::id))
                .toList();
    }
    public List<Activity> recentActivities(int limit) {
        int bounded = Math.max(1, Math.min(200, limit));
        record Row(long allianceId, String allianceName, String countryId, int allianceLevel, Order order) {}
        var rows = jdbc.query(
                "SELECT o.id, o.alliance_id, a.name AS alliance_name, a.country_id, a.kills AS alliance_kills, "
                        + "o.kind, o.city_id, o.arrive_at, o.priority, o.status, o.reason, o.expires_at "
                        + "FROM alliance_order o JOIN alliance a ON a.id = o.alliance_id "
                        + "ORDER BY (o.status = 'ACTIVE') DESC, o.id DESC LIMIT ?",
                (r, i) -> new Row(
                        r.getLong("alliance_id"),
                        r.getString("alliance_name"),
                        r.getString("country_id"),
                        levelForKills(r.getLong("alliance_kills")),
                        new Order(r.getLong("id"), r.getLong("alliance_id"), r.getString("kind"), r.getString("city_id"),
                                r.getTimestamp("arrive_at").toInstant(), r.getInt("priority"), r.getString("status"),
                                r.getString("reason"), r.getTimestamp("expires_at").toInstant())),
                bounded);
        if (rows.isEmpty()) return List.of();
        List<Long> orderIds = rows.stream().map(r -> r.order().id()).toList();
        String placeholders = String.join(",", Collections.nCopies(orderIds.size(), "?"));
        Object[] idArgs = orderIds.toArray();
        Map<Long, List<Response>> responsesByOrder = new HashMap<>();
        jdbc.query("SELECT r.*, u.username FROM alliance_response r JOIN game_user u ON u.id = r.user_id "
                        + "WHERE r.order_id IN (" + placeholders + ") ORDER BY r.order_id, r.user_id",
                rs -> {
                    responsesByOrder.computeIfAbsent(rs.getLong("order_id"), k -> new ArrayList<>())
                            .add(new Response(rs.getLong("user_id"), rs.getString("username"), rs.getString("status"),
                                    rs.getString("reason"), rs.getInt("committed"), rs.getInt("available"), rs.getDouble("score")));
                }, idArgs);
        Map<Long, List<Assignment>> assignmentsByOrder = new HashMap<>();
        jdbc.query("SELECT * FROM alliance_assignment WHERE order_id IN (" + placeholders + ") ORDER BY order_id, id",
                rs -> {
                    assignmentsByOrder.computeIfAbsent(rs.getLong("order_id"), k -> new ArrayList<>())
                            .add(new Assignment(rs.getString("army_id"), rs.getLong("user_id"), rs.getString("status"),
                                    rs.getString("reason")));
                }, idArgs);
        return rows.stream()
                .map(r -> new Activity(
                        r.allianceId(), r.allianceName(), r.countryId(), r.allianceLevel(), r.order(),
                        responsesByOrder.getOrDefault(r.order().id(), List.of()),
                        assignmentsByOrder.getOrDefault(r.order().id(), List.of())))
                .toList();
    }
    private static int levelForKills(long kills) {
        long remaining=kills;
        int level=1;
        while(level<28 && remaining>=2000L*level) {
            remaining-=2000L*level;
            level++;
        }
        return level;
    }
    private List<Group> groups(String where,Object... arg) {
        return jdbc.query("SELECT a.*, (SELECT count(*) FROM alliance_member m WHERE m.alliance_id=a.id) AS members FROM alliance a "+where+" ORDER BY a.id",
                (r,i)->{
                    long kills=r.getLong("kills");
                    int level=levelForKills(kills);
                    return new Group(r.getLong("id"),r.getString("name"),r.getString("country_id"),r.getLong("leader_id"),kills,
                            level,6+2*(level-1),r.getInt("members"),r.getInt("minimum_level"),r.getBoolean("invite_only"));
                },arg);
    }
    public Group group(long id) {
        var rows=groups("WHERE a.id=?",id);
        if(rows.isEmpty()) throw ApiException.notFound("ALLIANCE_NOT_FOUND","Alliance not found.");
        return rows.getFirst();
    }
    public Detail detail(long user,long id) {
        Group g=group(id);
        if(!g.countryId().equals(country(user))) throw ApiException.conflict("OTHER_COUNTRY","Choose an alliance in your country.");
        return detail(g,Objects.equals(membership(user),id));
    }
    public Detail adminDetail(long id) { return detail(group(id),true); }
    private Detail detail(Group g,boolean includeOrders) {
        long id=g.id();
        var members=jdbc.query("SELECT u.id,u.username,u.is_bot,"
                +"(SELECT coalesce((p.state->>'kills')::bigint,0) FROM player_state p WHERE p.user_id=u.id) AS kills,"
                +"(SELECT count(*) FROM army a WHERE a.user_id=u.id) AS armies,"
                +"(SELECT coalesce(sum((s->>'count')::bigint),0) FROM army a, jsonb_array_elements(a.state->'slots') s WHERE a.user_id=u.id) AS soldiers,"
                +"(SELECT coalesce(sum((s->>'count')::bigint),0) FROM player_state p, jsonb_array_elements(p.state->'lands') l, jsonb_array_elements(l->'soldiers') s WHERE p.user_id=u.id) AS reserves "
                +"FROM alliance_member m JOIN game_user u ON u.id=m.user_id WHERE m.alliance_id=? ORDER BY u.id",
                (r,i)->new Member(r.getLong("id"),r.getString("username"),r.getBoolean("is_bot"),r.getInt("armies"),r.getLong("soldiers"),r.getLong("reserves"),r.getLong("kills")),id);
        Order o=latest(id);
        // Orders/intent are shared within an alliance, not with unrelated players.
        if(!includeOrders) return new Detail(g,members,null,List.of(),List.of(),List.of());
        var details=orders(id).stream().filter(order->order.status().equals("ACTIVE")).map(this::orderDetail).toList();
        var latest=o==null?null:orderDetail(o);
        return new Detail(g,members,o,latest==null?List.of():latest.responses(),latest==null?List.of():latest.assignments(),details);
    }
    private OrderDetail orderDetail(Order o) {
        var responses=o==null?List.<Response>of():jdbc.query("SELECT r.*,u.username FROM alliance_response r JOIN game_user u ON u.id=r.user_id WHERE order_id=? ORDER BY user_id",
                (r,i)->new Response(r.getLong("user_id"),r.getString("username"),r.getString("status"),r.getString("reason"),r.getInt("committed"),r.getInt("available"),r.getDouble("score")),o.id());
        var assignments=o==null?List.<Assignment>of():jdbc.query("SELECT * FROM alliance_assignment WHERE order_id=? ORDER BY id",
                (r,i)->new Assignment(r.getString("army_id"),r.getLong("user_id"),r.getString("status"),r.getString("reason")),o.id());
        return new OrderDetail(o,responses,assignments);
    }
    @Transactional public Group create(long user,String name) {
        armies.lockCommands();
        if(name==null || name.strip().isEmpty() || name.strip().length()>48) throw ApiException.badRequest("INVALID_NAME","Use an alliance name of 1–48 characters.");
        if(membership(user)!=null) throw ApiException.conflict("ALREADY_JOINED","Leave your existing alliance first.");
        long id=jdbc.queryForObject("INSERT INTO alliance(name,country_id,leader_id,next_plan_at) VALUES (?,?,?,?) RETURNING id",Long.class,name.strip(),country(user),user,Timestamp.from(clock.instant()));
        jdbc.update("INSERT INTO alliance_member(user_id,alliance_id) VALUES (?,?)",user,id);
        return group(id);
    }
    @Transactional public void join(long user,long id) {
        armies.lockCommands(); Group g=group(id);
        if(!country(user).equals(g.countryId())) throw ApiException.conflict("OTHER_COUNTRY","Alliance members must belong to the same country.");
        if(membership(user)!=null) throw ApiException.conflict("ALREADY_JOINED","Leave your existing alliance first.");
        if(g.members()>=g.capacity()) throw ApiException.conflict("ALLIANCE_FULL","This alliance has reached its member limit.");
        if(playerLevel(user)<g.minimumLevel()) throw ApiException.conflict("LEVEL_REQUIRED","Your player level is below the alliance minimum.");
        if(!admissionAllowed(user,g)) throw ApiException.conflict("INVITATION_REQUIRED","Ask the leader for an invitation to this alliance.");
        jdbc.update("INSERT INTO alliance_member(user_id,alliance_id) VALUES (?,?)",user,id);
        jdbc.update("DELETE FROM alliance_invitation WHERE user_id=? AND status='INVITED'",user);
    }
    public int playerLevel(long user) {
        long kills=jdbc.queryForObject("SELECT coalesce((state->>'kills')::bigint,0) FROM player_state WHERE user_id=?",Long.class,user);
        return com.fourbanners.server.economy.Progression.level(kills,com.fourbanners.server.economy.Progression.PLAYER_BASE);
    }
    private boolean admissionAllowed(long user,Group g) {
        var status=jdbc.queryForList("SELECT status FROM alliance_invitation WHERE alliance_id=? AND user_id=?",String.class,g.id(),user);
        return status.isEmpty()?!g.inviteOnly():status.getFirst().equals("INVITED");
    }
    public boolean canJoin(long user,Group g) {
        return country(user).equals(g.countryId()) && g.members()<g.capacity() && playerLevel(user)>=g.minimumLevel() && admissionAllowed(user,g);
    }
    public List<Invitation> invitations(long user) {
        return jdbc.query("SELECT i.*,u.username FROM alliance_invitation i JOIN game_user u ON u.id=i.user_id JOIN alliance a ON a.id=i.alliance_id WHERE i.status='INVITED' AND (i.user_id=? OR a.leader_id=?) ORDER BY i.alliance_id,i.user_id",
                (r,i)->new Invitation(r.getLong("alliance_id"),r.getLong("user_id"),r.getString("username")),user,user);
    }
    @Transactional public void recruitment(long user,long id,Recruitment settings) {
        armies.lockCommands();requireLeader(user,id);
        if(settings==null || settings.minimumLevel()<1 || settings.minimumLevel()>50) throw ApiException.badRequest("INVALID_LEVEL","Minimum player level must be between 1 and 50.");
        jdbc.update("UPDATE alliance SET minimum_level=?,invite_only=? WHERE id=?",settings.minimumLevel(),settings.inviteOnly(),id);
    }
    @Transactional public void invite(long user,long id,String username) {
        armies.lockCommands();requireLeader(user,id);Group g=group(id);
        var users=jdbc.queryForList("SELECT id FROM game_user WHERE lower(username)=lower(?)",Long.class,username);
        if(users.isEmpty()) throw ApiException.notFound("PLAYER_NOT_FOUND","Player not found.");
        long target=users.getFirst();
        if(!g.countryId().equals(country(target))) throw ApiException.conflict("OTHER_COUNTRY","Invite a player in your country.");
        if(membership(target)!=null) throw ApiException.conflict("ALREADY_JOINED","This player already belongs to an alliance.");
        if(playerLevel(target)<g.minimumLevel()) throw ApiException.conflict("LEVEL_REQUIRED","This player is below the alliance minimum.");
        if(g.members()>=g.capacity()) throw ApiException.conflict("ALLIANCE_FULL","This alliance has reached its member limit.");
        jdbc.update("INSERT INTO alliance_invitation VALUES (?,?,'INVITED') ON CONFLICT(alliance_id,user_id) DO UPDATE SET status='INVITED'",id,target);
    }
    @Transactional public void kick(long user,long id,long target) {
        armies.lockCommands();requireLeader(user,id);
        if(user==target) throw ApiException.conflict("TRANSFER_LEADERSHIP","The leader cannot remove themselves.");
        if(!Objects.equals(membership(target),id)) throw ApiException.conflict("NOT_A_MEMBER","Choose an alliance member.");
        leave(target);
        jdbc.update("INSERT INTO alliance_invitation VALUES (?,?,'REMOVED') ON CONFLICT(alliance_id,user_id) DO UPDATE SET status='REMOVED'",id,target);
        jdbc.update("UPDATE ai_bot SET next_alliance_at=? WHERE user_id=?",Timestamp.from(clock.instant()),target);
    }
    @Transactional public void decline(long user,long id) {
        jdbc.update("DELETE FROM alliance_invitation WHERE alliance_id=? AND user_id=? AND status='INVITED'",id,user);
    }
    @Transactional public void leave(long user) {
        armies.lockCommands(); Long id=membership(user); if(id==null)return;
        Group g=group(id);
        if(g.leaderId()==user && g.members()>1) throw ApiException.conflict("TRANSFER_LEADERSHIP","Transfer leadership before leaving.");
        jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason='Member left; existing travel continues.' WHERE user_id=? AND status IN ('PLANNED','MOVING','ARRIVED')",user);
        jdbc.update("DELETE FROM alliance_member WHERE user_id=?",user);
        if(g.members()==1) jdbc.update("DELETE FROM alliance WHERE id=?",id);
    }
    @Transactional public void transfer(long user,long id,long successor) {
        armies.lockCommands(); requireLeader(user,id);
        if(!Objects.equals(membership(successor),id)) throw ApiException.conflict("NOT_A_MEMBER","Choose an alliance member.");
        jdbc.update("UPDATE alliance SET leader_id=? WHERE id=?",successor,id);
    }
    private void requireLeader(long user,long id) {
        if(group(id).leaderId()!=user) throw ApiException.conflict("LEADER_ONLY","Only the alliance leader can manage this alliance.");
    }
    @Transactional public Order issue(long user,long id,Request request) {
        armies.lockCommands(); requireLeader(user,id);
        if(request==null || !List.of("ASSEMBLE","ATTACK","DEFEND","DONATE").contains(request.kind()==null?"":request.kind())
                || request.priority()<1 || request.priority()>5 || request.arriveAt()==null
                || !request.arriveAt().isAfter(clock.instant().plusSeconds(10)) || request.arriveAt().isAfter(clock.instant().plus(Duration.ofDays(1))))
            throw ApiException.badRequest("INVALID_ORDER","Choose an objective, priority 1–5, and arrival between 10 seconds and 24 hours from now.");
        var city=world.city(request.cityId());
        if(city==null)throw ApiException.notFound("CITY_NOT_FOUND","City not found.");
        boolean friendly=group(id).countryId().equals(city.countryId());
        if(friendly==request.kind().equals("ATTACK")) throw ApiException.conflict("INVALID_TARGET","Attack non-friendly cities; assemble and defend friendly cities.");
        Instant expires=request.expiresAt()==null?request.arriveAt().plusSeconds(request.kind().equals("ATTACK")?30:3600):request.expiresAt();
        if(!expires.isAfter(request.arriveAt()) || expires.isAfter(request.arriveAt().plus(Duration.ofDays(7))))
            throw ApiException.badRequest("INVALID_ORDER","Expiry must be after arrival and within seven days of it.");
        if(orders(id).stream().filter(o->o.status().equals("ACTIVE")).count()>=10) throw ApiException.conflict("ORDER_LIMIT","An alliance can have at most ten active orders.");
        jdbc.update("INSERT INTO alliance_order(alliance_id,kind,city_id,arrive_at,priority,reason,created_at,next_review_at,expires_at) VALUES (?,?,?,?,?,?,?,?,?)",
                id,request.kind(),request.cityId(),Timestamp.from(request.arriveAt()),request.priority(),"Leader objective; AI members assess readiness independently.",Timestamp.from(clock.instant()),Timestamp.from(clock.instant()),Timestamp.from(expires));
        return latest(id);
    }
    @Transactional public void cancel(long user,long id) {
        armies.lockCommands(); requireLeader(user,id);
        jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason='Order cancelled; existing travel continues.' WHERE order_id IN (SELECT id FROM alliance_order WHERE alliance_id=? AND status='ACTIVE') AND status IN ('PLANNED','MOVING')",id);
        jdbc.update("UPDATE alliance_order SET status='CANCELLED' WHERE alliance_id=? AND status='ACTIVE'",id);
    }
    public Order latest(long id) {
        var rows=orders(id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public List<Order> orders(long id) {
        return jdbc.query("SELECT * FROM alliance_order WHERE alliance_id=? ORDER BY id DESC",(r,i)->new Order(r.getLong("id"),id,r.getString("kind"),r.getString("city_id"),r.getTimestamp("arrive_at").toInstant(),r.getInt("priority"),r.getString("status"),r.getString("reason"),r.getTimestamp("expires_at").toInstant()),id);
    }
    @Transactional public void cancelOrder(long user,long id,long orderId) {
        armies.lockCommands();requireLeader(user,id);
        if(orders(id).stream().noneMatch(o->o.id()==orderId)) throw ApiException.notFound("ORDER_NOT_FOUND","Order not found.");
        jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason='Order cancelled; existing travel continues.' WHERE order_id=? AND status IN ('PLANNED','MOVING')",orderId);
        jdbc.update("UPDATE alliance_order SET status='CANCELLED' WHERE id=? AND status='ACTIVE'",orderId);
    }
}
