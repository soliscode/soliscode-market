-- V1__init_config_tables.sql
-- Creates the four configuration tables for the JDBC config source.

CREATE TABLE market_config_properties (
    key   VARCHAR(255) PRIMARY KEY,
    value VARCHAR(1000) NOT NULL
);

CREATE TABLE market_instruments (
    id             INTEGER     PRIMARY KEY,
    symbol         VARCHAR(20) NOT NULL UNIQUE,
    tick_size      INTEGER     NOT NULL,
    min_price      BIGINT,
    max_price      BIGINT,
    min_qty        BIGINT,
    max_qty        BIGINT,
    lot_size       INTEGER,
    pb_enabled     BOOLEAN,
    pb_reference   VARCHAR(20),  -- LAST_TRADE | BEST_OPPOSITE
    pb_width_bps   INTEGER
);

CREATE TABLE market_sessions (
    sender_comp_id       VARCHAR(64) NOT NULL,
    target_comp_id       VARCHAR(64) NOT NULL,
    heartbeat_interval   INTEGER     NOT NULL DEFAULT 30,
    cancel_on_disconnect BOOLEAN     NOT NULL DEFAULT TRUE,
    PRIMARY KEY (sender_comp_id, target_comp_id)
);

CREATE TABLE market_session_instruments (
    sender_comp_id VARCHAR(64) NOT NULL,
    target_comp_id VARCHAR(64) NOT NULL,
    instrument_id  INTEGER     NOT NULL REFERENCES market_instruments(id),
    PRIMARY KEY (sender_comp_id, target_comp_id, instrument_id),
    FOREIGN KEY (sender_comp_id, target_comp_id)
        REFERENCES market_sessions(sender_comp_id, target_comp_id)
);
