package com.fourbanners.server.economy;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSONB persistence for {@link PlayerState}. {@link #lockAndLoad} must be called inside a
 * transaction; the row lock serializes all economy mutations of one player.
 */
@Repository
public class PlayerStateStore {

    public record Locked(long userId, String username, String countryId, PlayerState state) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PlayerStateStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** Locks the player's row (FOR UPDATE) and returns its state, or null if absent. */
    public Locked lockAndLoad(long userId) {
        List<Locked> rows = jdbc.query(
                "SELECT p.user_id, u.username, p.country_id, p.state::text FROM player_state p "
                        + "JOIN game_user u ON u.id = p.user_id WHERE p.user_id = ? FOR UPDATE OF p",
                (rs, i) -> new Locked(rs.getLong(1), rs.getString(2), rs.getString(3), read(rs.getString(4))),
                userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Loads state for a row the caller has already locked. */
    public PlayerState load(long userId) {
        return read(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id = ?", String.class, userId));
    }

    /** Read-only detached aggregate with player metadata; no row lock is taken. */
    public Locked loadDetached(long userId) {
        List<Locked> rows = jdbc.query(
                "SELECT p.user_id, u.username, p.country_id, p.state::text FROM player_state p "
                        + "JOIN game_user u ON u.id = p.user_id WHERE p.user_id = ?",
                (rs, i) -> new Locked(rs.getLong(1), rs.getString(2), rs.getString(3), read(rs.getString(4))), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void save(long userId, PlayerState state) {
        jdbc.update("UPDATE player_state SET state = ?::jsonb, updated_at = now() WHERE user_id = ?", write(state), userId);
    }

    public void insert(long userId, String countryId, String homeCityId, PlayerState state) {
        jdbc.update("INSERT INTO player_state (user_id, country_id, home_city_id, state) VALUES (?, ?, ?, ?::jsonb)",
                userId, countryId, homeCityId, write(state));
    }

    private PlayerState read(String json) {
        try {
            return mapper.readValue(json, PlayerState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt player state", e);
        }
    }

    private String write(PlayerState state) {
        try {
            return mapper.writeValueAsString(state);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
