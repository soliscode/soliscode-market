-- V10__instruments_store.sql
-- Feature 041 / T-0294: market_instruments holds each instrument as the venue last had it, so
-- that with the JDBC config source an instrument edited at runtime keeps its edit after a
-- restart. InstrumentJdbcStore writes every create and update, and at start-up applies each row
-- over the instrument the settings define.
--
-- instrument_json is the instrument in full (the broadcast's JSON form), which the store reads
-- back. The other columns repeat its fields for queries and reports; the reference columns are
-- Feature 041's reference data.

ALTER TABLE market_instruments ALTER COLUMN lot_size SET DATA TYPE BIGINT;

ALTER TABLE market_instruments ADD COLUMN max_order_size     BIGINT;
ALTER TABLE market_instruments ADD COLUMN trading_mode       VARCHAR(8);
ALTER TABLE market_instruments ADD COLUMN min_display_qty    BIGINT;
ALTER TABLE market_instruments ADD COLUMN group_id           VARCHAR(64);
ALTER TABLE market_instruments ADD COLUMN security_type      VARCHAR(32);
ALTER TABLE market_instruments ADD COLUMN security_id        VARCHAR(32);
ALTER TABLE market_instruments ADD COLUMN security_id_source VARCHAR(16);
ALTER TABLE market_instruments ADD COLUMN coupon_rate        DECIMAL(19, 9);
ALTER TABLE market_instruments ADD COLUMN maturity_date      DATE;
ALTER TABLE market_instruments ADD COLUMN issue_date         DATE;
ALTER TABLE market_instruments ADD COLUMN currency           VARCHAR(3);
ALTER TABLE market_instruments ADD COLUMN created_at_nanos   BIGINT;
ALTER TABLE market_instruments ADD COLUMN updated_at_nanos   BIGINT;
ALTER TABLE market_instruments ADD COLUMN instrument_json    VARCHAR(65536);
