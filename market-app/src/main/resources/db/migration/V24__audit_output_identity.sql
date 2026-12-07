-- T-0524 (ADR 063, section 3): audit's trade records are keyed by the identity of the record they were made
-- from. A record of a matching cluster's output: its shard (shard_id), incarnation, command number (seq_no)
-- and count within the command (record_n), with its record number and the log position of its entry. A record
-- of a queue (matching's event log, the RFQ journal): its source and queue index, with incarnation and count 0.
-- A record fed by the pollers keeps no key (NULLs never match the constraint). The places audit reached in each
-- shard of each log are kept in the same transaction as its rows.

ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS log_incarnation BIGINT;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS record_n INTEGER;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS record_no BIGINT DEFAULT 0 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS log_position BIGINT DEFAULT 0 NOT NULL;

-- The rows there are were read from a queue, or fed (no key): the key's new parts are 0, or stay NULL.
UPDATE market_trade_records SET log_incarnation = 0, record_n = 0 WHERE seq_no IS NOT NULL;

ALTER TABLE market_trade_records DROP CONSTRAINT IF EXISTS uq_trade_records_shard_seq;
ALTER TABLE market_trade_records ADD CONSTRAINT uq_trade_records_identity
    UNIQUE (shard_id, log_incarnation, seq_no, record_n);

CREATE TABLE IF NOT EXISTS audit_output_places (
    shard_id          INTEGER   NOT NULL,
    first_incarnation BIGINT    NOT NULL,
    incarnation       BIGINT    NOT NULL,
    command_no        BIGINT    NOT NULL,
    record_n          INTEGER   NOT NULL,
    record_no         BIGINT    NOT NULL,
    log_position      BIGINT    NOT NULL,
    updated_at        TIMESTAMP NOT NULL,
    PRIMARY KEY (shard_id, first_incarnation)
);
