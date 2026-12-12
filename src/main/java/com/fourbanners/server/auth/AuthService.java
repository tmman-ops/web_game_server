package com.fourbanners.server.auth;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.economy.EconomyService;
import com.fourbanners.server.economy.PlayerStateStore;

@Service
public class AuthService {

    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{3,24}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PasswordEncoder encoder;
    private final EconomyService economy;
    private final PlayerStateStore store;
    private final String dummyHash;

    public AuthService(JdbcTemplate jdbc, TransactionTemplate tx, PasswordEncoder encoder, EconomyService economy,
                       PlayerStateStore store) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.encoder = encoder;
        this.economy = economy;
        this.store = store;
        // Used to spend comparable time when the username does not exist.
        this.dummyHash = encoder.encode("timing-equalizer-not-a-password");
    }

    public static void validate(String username, String password) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw ApiException.badRequest("INVALID_USERNAME", "Username must be 3-24 ASCII letters, digits or underscores.");
        }
        if (password == null || password.length() < 10 || password.length() > 128) {
            throw ApiException.badRequest("INVALID_PASSWORD", "Password must be 10-128 characters.");
        }
    }

    /** Creates the account and its player (country, home city, starter land) atomically. */
    public GamePrincipal register(String username, String password, String chosenCountry) {
        validate(username, password);
        return createPlayer(username, encoder.encode(password), chosenCountry, false);
    }

    /** Creates a non-login bot account. The random credential is discarded and cannot be recovered. */
    public GamePrincipal registerBot(String username) {
        return registerBot(username, null);
    }

    public GamePrincipal registerBot(String username, String countryId) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw ApiException.badRequest("INVALID_USERNAME", "Bot username must be 3-24 ASCII letters, digits or underscores.");
        }
        return createPlayer(username, encoder.encode(UUID.randomUUID() + "-" + UUID.randomUUID()), countryId, true);
    }

    private GamePrincipal createPlayer(String username, String hash, String chosenCountry, boolean bot) {
        try {
            return tx.execute(status -> {
                Long id = jdbc.queryForObject("INSERT INTO game_user (username, password_hash, is_bot) VALUES (?, ?, ?) RETURNING id",
                        Long.class, username, hash, bot);
                // Serialize country assignment so concurrent registrations balance correctly.
                jdbc.queryForList("SELECT id FROM country ORDER BY sort_order FOR UPDATE", String.class);
                Map<String, Object> pick = jdbc.queryForMap(
                        "SELECT c.id AS country_id, "
                                + " (SELECT count(*) FROM player_state p WHERE p.country_id = c.id) AS players "
                                + "FROM country c WHERE EXISTS (SELECT 1 FROM city ci WHERE ci.country_id = c.id) "
                                + "ORDER BY players, c.sort_order LIMIT 1");
                String countryId = (String) pick.get("country_id");
                if (chosenCountry != null) {
                    List<String> available = jdbc.queryForList(
                            "SELECT id FROM country WHERE id = ? AND EXISTS "
                                    + "(SELECT 1 FROM city WHERE country_id = country.id)", String.class, chosenCountry);
                    if (available.isEmpty()) {
                        throw ApiException.badRequest("INVALID_COUNTRY", "Choose a surviving country on this server.");
                    }
                    countryId = chosenCountry;
                }
                String homeCity = jdbc.queryForObject(
                        "SELECT ci.id FROM city ci WHERE ci.country_id = ? "
                                + "ORDER BY ci.initial DESC, (SELECT count(*) FROM player_state p WHERE p.home_city_id = ci.id), ci.sort_order LIMIT 1",
                        String.class, countryId);
                store.insert(id, countryId, homeCity, economy.newPlayerState(homeCity));
                return new GamePrincipal(id, username);
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("USERNAME_TAKEN", "That username is already taken.");
        }
    }

    /** Returns the principal, or throws a generic error that does not reveal which part was wrong. */
    public GamePrincipal authenticate(String username, String password) {
        if (username == null || password == null || username.length() > 64 || password.length() > 128) {
            encoder.matches("x", dummyHash);
            throw invalid();
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_hash, is_bot FROM game_user WHERE lower(username) = lower(?)", username);
        if (rows.isEmpty()) {
            encoder.matches(password, dummyHash);
            throw invalid();
        }
        Map<String, Object> row = rows.get(0);
        if (Boolean.TRUE.equals(row.get("is_bot"))) {
            encoder.matches(password, (String) row.get("password_hash"));
            throw invalid();
        }
        if (!encoder.matches(password, (String) row.get("password_hash"))) {
            throw invalid();
        }
        return new GamePrincipal(((Number) row.get("id")).longValue(), (String) row.get("username"));
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid username or password.");
    }
}
