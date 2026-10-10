-- Economy alpha schema.
--
-- Storage model (single-instance alpha): credentials and the seeded world are relational;
-- each player's private economy (money, lands, buildings, reserves, leaders, cooldowns,
-- settlement timestamps) is one JSONB aggregate in player_state. Every economy command
-- locks that row (SELECT ... FOR UPDATE), settles elapsed production, mutates, and writes it
-- back in a single transaction.

CREATE TABLE game_user (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username      VARCHAR(24)  NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX game_user_username_lower_ux ON game_user (lower(username));

CREATE TABLE world_meta (
    id          SMALLINT PRIMARY KEY CHECK (id = 1),
    seed        BIGINT       NOT NULL,
    season_id   VARCHAR(32)  NOT NULL,
    season_name VARCHAR(100) NOT NULL,
    starts_at   TIMESTAMPTZ  NOT NULL,
    ends_at     TIMESTAMPTZ  NOT NULL,
    status      VARCHAR(32)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE country (
    id         VARCHAR(32) PRIMARY KEY,
    name       VARCHAR(64) NOT NULL,
    name_zh    VARCHAR(64) NOT NULL,
    color      VARCHAR(16) NOT NULL,
    sort_order INT         NOT NULL
);

CREATE TABLE city (
    id               VARCHAR(16) PRIMARY KEY,
    name             VARCHAR(64) NOT NULL,
    name_zh          VARCHAR(64) NOT NULL,
    x                INT         NOT NULL CHECK (x BETWEEN 0 AND 1600),
    y                INT         NOT NULL CHECK (y BETWEEN 0 AND 1000),
    country_id       VARCHAR(32) REFERENCES country (id),
    multiplier       NUMERIC(3, 1) NOT NULL CHECK (multiplier IN (1.0, 1.5, 3.0)),
    initial          BOOLEAN     NOT NULL,
    neutral_soldiers INT         NOT NULL CHECK (neutral_soldiers >= 0),
    sort_order       INT         NOT NULL
);

CREATE TABLE route (
    from_city VARCHAR(16) NOT NULL REFERENCES city (id),
    to_city   VARCHAR(16) NOT NULL REFERENCES city (id),
    PRIMARY KEY (from_city, to_city),
    CHECK (from_city < to_city)
);

CREATE TABLE player_state (
    user_id      BIGINT PRIMARY KEY REFERENCES game_user (id),
    country_id   VARCHAR(32) NOT NULL REFERENCES country (id),
    home_city_id VARCHAR(16) NOT NULL REFERENCES city (id),
    state        JSONB       NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX player_state_country_ix ON player_state (country_id);

-- Effective balance that player state has been settled against. On startup a changed
-- balance file is only applied after every player is settled up to "now" with this one.
CREATE TABLE balance_state (
    id        SMALLINT PRIMARY KEY CHECK (id = 1),
    balance   JSONB       NOT NULL,
    loaded_at TIMESTAMPTZ NOT NULL
);

-- Spring Session JDBC (copied from spring-session-jdbc schema-postgresql.sql).
CREATE TABLE SPRING_SESSION (
    PRIMARY_ID            CHAR(36) NOT NULL,
    SESSION_ID            CHAR(36) NOT NULL,
    CREATION_TIME         BIGINT   NOT NULL,
    LAST_ACCESS_TIME      BIGINT   NOT NULL,
    MAX_INACTIVE_INTERVAL INT      NOT NULL,
    EXPIRY_TIME           BIGINT   NOT NULL,
    PRINCIPAL_NAME        VARCHAR(100),
    CONSTRAINT SPRING_SESSION_PK PRIMARY KEY (PRIMARY_ID)
);
CREATE UNIQUE INDEX SPRING_SESSION_IX1 ON SPRING_SESSION (SESSION_ID);
CREATE INDEX SPRING_SESSION_IX2 ON SPRING_SESSION (EXPIRY_TIME);
CREATE INDEX SPRING_SESSION_IX3 ON SPRING_SESSION (PRINCIPAL_NAME);

CREATE TABLE SPRING_SESSION_ATTRIBUTES (
    SESSION_PRIMARY_ID CHAR(36)     NOT NULL,
    ATTRIBUTE_NAME     VARCHAR(200) NOT NULL,
    ATTRIBUTE_BYTES    BYTEA        NOT NULL,
    CONSTRAINT SPRING_SESSION_ATTRIBUTES_PK PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
    CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK FOREIGN KEY (SESSION_PRIMARY_ID)
        REFERENCES SPRING_SESSION (PRIMARY_ID) ON DELETE CASCADE
);
