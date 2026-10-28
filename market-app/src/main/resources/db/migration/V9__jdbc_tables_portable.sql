-- V9__jdbc_tables_portable.sql
-- T-0296: every table the venue writes through JDBC exists after a migration from an empty
-- database, on H2 and on PostgreSQL.
--
-- 1. The reference prices no longer reference market_instruments. Instruments come from the
--    settings and the admin broadcast; nothing writes market_instruments, so every reference
--    price insert failed on the foreign key. V2 declared the key inline without a name, so the
--    table is rebuilt (the constraint's generated name differs between databases) and its rows
--    are kept.

CREATE TABLE market_reference_prices_v9 (
    instrument_id      INTEGER     NOT NULL PRIMARY KEY,
    clob_last_px       BIGINT      NOT NULL,
    rfq_last_px        BIGINT,
    last_update_source VARCHAR(4)  NOT NULL,  -- 'CLOB' or 'RFQ'
    updated_at         TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO market_reference_prices_v9
       (instrument_id, clob_last_px, rfq_last_px, last_update_source, updated_at)
SELECT instrument_id, clob_last_px, rfq_last_px, last_update_source, updated_at
  FROM market_reference_prices;

DROP TABLE market_reference_prices;

ALTER TABLE market_reference_prices_v9 RENAME TO market_reference_prices;

-- 2. The audit writer's tables (market-audit JdbcTradeRecordWriter and
--    JdbcAuditEventLogWatermark), which no migration created. A record is unique by the shard
--    and event-log position that produced it, so a replay writes it once. IF NOT EXISTS keeps a
--    table an operator created by hand.

CREATE TABLE IF NOT EXISTS market_trade_records (
    shard_id        INTEGER,        -- with seq_no, the event that made the record; NULL when
    seq_no          BIGINT,         -- written without one (NULLs never match the constraint)
    order_id        BIGINT         NOT NULL,
    instrument_id   INTEGER        NOT NULL,
    side            INTEGER        NOT NULL,
    fill_price      DECIMAL(19, 9) NOT NULL,
    fill_qty        BIGINT         NOT NULL,
    cum_qty         BIGINT         NOT NULL,
    leaves_qty      BIGINT         NOT NULL,
    timestamp_nanos BIGINT         NOT NULL,
    CONSTRAINT uq_trade_records_shard_seq UNIQUE (shard_id, seq_no)
);

CREATE TABLE IF NOT EXISTS audit_watermarks (
    shard_id   INTEGER   PRIMARY KEY,
    position   BIGINT    NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

-- 3. The RFQ dealer allowlist DealerListLoader reads at start-up on the JDBC source (the
--    instruments' rfq.dealers in the settings), which no migration created: one row per
--    instrument and dealer TargetCompID. Operators fill it; nothing writes it.

CREATE TABLE IF NOT EXISTS rfq_dealer_allowlist (
    instrument_id  INTEGER     NOT NULL,
    dealer_comp_id VARCHAR(64) NOT NULL,
    PRIMARY KEY (instrument_id, dealer_comp_id)
);
