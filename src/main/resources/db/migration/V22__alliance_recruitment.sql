ALTER TABLE alliance ADD COLUMN minimum_level INTEGER NOT NULL DEFAULT 1 CHECK (minimum_level BETWEEN 1 AND 50);
ALTER TABLE alliance ADD COLUMN invite_only BOOLEAN NOT NULL DEFAULT false;
CREATE TABLE alliance_invitation (
    alliance_id BIGINT NOT NULL REFERENCES alliance(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES game_user(id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL CHECK (status IN ('INVITED','REMOVED')),
    PRIMARY KEY (alliance_id,user_id)
);
