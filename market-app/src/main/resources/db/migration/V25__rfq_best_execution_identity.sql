-- T-0617 (ADR 067, section 4): audit's best-execution rows are keyed by the identity of the RFQ output record they
-- were made from, as its trade records are (V24): RFQ's shard (shard_id, 15), the record's incarnation, its command
-- number (seq_no) and its count within the command (record_n), with its record number and the log position of its
-- entry. A row read from the RFQ journal before this task: its source and queue index, with incarnation and count 0.
-- A row fed by the pollers keeps no key (NULLs never match the constraint).

ALTER TABLE market_rfq_best_execution ADD COLUMN IF NOT EXISTS log_incarnation BIGINT;
ALTER TABLE market_rfq_best_execution ADD COLUMN IF NOT EXISTS record_n INTEGER;
ALTER TABLE market_rfq_best_execution ADD COLUMN IF NOT EXISTS record_number BIGINT DEFAULT 0 NOT NULL;
ALTER TABLE market_rfq_best_execution ADD COLUMN IF NOT EXISTS log_position BIGINT DEFAULT 0 NOT NULL;

-- The rows there are were read from a queue, or fed (no key): the key's new parts are 0, or stay NULL.
UPDATE market_rfq_best_execution SET log_incarnation = 0, record_n = 0 WHERE seq_no IS NOT NULL;

ALTER TABLE market_rfq_best_execution DROP CONSTRAINT IF EXISTS uq_rfq_best_execution_shard_seq;
ALTER TABLE market_rfq_best_execution ADD CONSTRAINT uq_rfq_best_execution_identity
    UNIQUE (shard_id, log_incarnation, seq_no, record_n);
