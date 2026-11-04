-- T-0307 (ADR 049): audit trade records are written for every trade, order book and RFQ, with what
-- an audit trail needs: the mechanism (ORDER_BOOK or RFQ), the ExecType (fills, busts, corrections),
-- the id both sides share (the fill id or the RFQ trade id), the original fill a bust or correction
-- names, the account, when it executed, and its trading date (yyyymmdd). shard_id and seq_no keep
-- naming the source (0 matching, 15 RFQ) and its position. Portable: H2 and PostgreSQL (T-0296).

ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS mechanism VARCHAR(16) DEFAULT 'ORDER_BOOK' NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS exec_type INTEGER DEFAULT 2 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS trade_id BIGINT DEFAULT 0 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS ref_trade_id BIGINT DEFAULT 0 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS account_id INTEGER DEFAULT 0 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS transact_time_ms BIGINT DEFAULT 0 NOT NULL;
ALTER TABLE market_trade_records ADD COLUMN IF NOT EXISTS trade_date INTEGER DEFAULT 0 NOT NULL;
