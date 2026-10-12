package com.fourbanners.server.admin;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Admin authorization backed by {@code game_user.is_admin} (default false). There is no signup or
 * configuration bypass; promote an account explicitly with SQL:
 * {@code UPDATE game_user SET is_admin = TRUE WHERE lower(username) = lower('name');}
 */
@Service
public class AdminAccess {

    private final JdbcTemplate jdbc;

    public AdminAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** True only if the account exists and is flagged admin; read from the database on every call. */
    public boolean isAdmin(long userId) {
        List<Boolean> rows = jdbc.queryForList("SELECT is_admin FROM game_user WHERE id = ?", Boolean.class, userId);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }
}
