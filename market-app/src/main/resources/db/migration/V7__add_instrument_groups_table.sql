-- V7__add_instrument_groups_table.sql
-- Feature 033 (Phase E): authoritative SQL snapshot of `InstrumentGroup`
-- entity state. The admin broadcast log is the durable source of truth;
-- `InstrumentGroupJdbcDualWriter` asynchronously projects mutations into
-- this table for external-query use (admin UI, reports, ops dashboards).
--
-- Log-first contract: a broadcast-log append can succeed while the JDBC
-- write is in-flight. External tools querying this table may briefly see
-- stale state after a mutation. Live processes read through the in-memory
-- overlay and are unaffected.
--
-- T-0296: the JSON columns are VARCHAR(65536), which H2 and PostgreSQL both accept (they were
-- CLOB, which PostgreSQL has no type for). V6 failed on every database before this, so no
-- database has applied this migration.

CREATE TABLE market_instrument_groups (
    group_id                       VARCHAR(64)   PRIMARY KEY,
    name                           VARCHAR(256)  NOT NULL,
    -- Three-state group-able fields. NULL means "no override at the group
    -- tier" — the resolver falls through to the venue default.
    trading_schedule_json          VARCHAR(65536)    NULL,
    rfq_quote_window_seconds       BIGINT            NULL,
    -- Comma-separated CompID list (same convention as
    -- market_sessions.allowed_instrument_ids). Empty string means
    -- "no override at the group tier" (the resolver falls through).
    rfq_dealers_csv                VARCHAR(2048) NOT NULL DEFAULT '',
    price_band_json                VARCHAR(65536)    NULL,
    -- F-018 placeholder fields. NULL means no override; F-018 may
    -- extend the schema with additional columns without touching the
    -- dual-writer contract.
    risk_max_order_notional        BIGINT            NULL,
    risk_max_daily_notional        BIGINT            NULL,
    risk_max_order_rate            INT               NULL,
    -- Comma-separated TradingMode names; same convention as
    -- rfq_dealers_csv (empty = no override).
    session_type_eligibility_csv   VARCHAR(256)  NOT NULL DEFAULT '',
    created_at_nanos               BIGINT        NOT NULL,
    updated_at_nanos               BIGINT        NOT NULL
);
