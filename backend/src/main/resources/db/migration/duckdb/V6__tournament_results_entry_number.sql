-- Phase 9's Winamax tournament import is the first code that ever writes tournament_results, and
-- the very first real summary files it was run against broke V1's primary key: a late-registration
-- re-entry is a second, separate entry by the same player into the SAME tournament id (e.g.
-- "TRIDENT SPACE KO(975836438)" and "ROTATION(976530875)" each have two summary blocks for Hero,
-- each with its own finish place, played duration and buy-in). V1's PRIMARY KEY (tournament_id,
-- player_id) can only hold one of them, and collapsing them would silently drop a real buy-in —
-- exactly the money data ROI% (docs/decisions/ADR-009-icm-bubble-factor-approximation.md) needs.
--
-- entry_number is 1-based, in the order the room's summary document lists the entries (which is
-- the order they were played in every sample seen so far). The Import Engine replaces every entry
-- of a (tournament_id, player_id) pair at once from a single summary file (delete, then insert
-- all entries the file has for that tournament), so the numbering is always re-derived from one
-- document, never mixed across two.
--
-- Drop-and-recreate rather than ALTER: DuckDB can't add/replace a PRIMARY KEY on an existing table,
-- and no code has ever inserted into tournament_results before this migration, so there is no data
-- to carry over (same reasoning V4 used for sessions/session_hands). The player_id -> players FK
-- stays a real, enforced constraint, as before.
DROP TABLE tournament_results;

CREATE TABLE tournament_results (
    tournament_id       TEXT NOT NULL,
    player_id           BIGINT NOT NULL REFERENCES players(player_id),
    entry_number        INTEGER NOT NULL, -- 1-based; > 1 only for re-entries into the same tournament
    tournament_name     TEXT NOT NULL,
    title_suffix        TEXT,
    buy_in_raw          TEXT NOT NULL,
    buy_in_total        DECIMAL(18,4) NOT NULL,
    registered_players  INTEGER,
    mode                TEXT,
    type                TEXT,
    speed               TEXT,
    flight_id           INTEGER,
    levels_raw          TEXT,
    prizepool           DECIMAL(18,4),
    started_at_raw      TEXT,
    played_duration_raw TEXT,
    finish_place        INTEGER,
    amount_won          DECIMAL(18,4),
    bounty_won          DECIMAL(18,4),
    PRIMARY KEY (tournament_id, player_id, entry_number)
);
