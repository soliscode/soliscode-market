-- V17__group_rfq_anonymization.sql
-- T-0313 (RQ-13): a group's RFQ disclosure model and anonymous minimum, two group-able fields
-- (Feature 033) that `InstrumentGroupJdbcDualWriter` projects with the rest of the group. NULL means
-- no override at the group tier: the resolver falls through to market.rfq.anonymization.strategy
-- and .min-dealers. The model is its name (FULL_DISCLOSURE, ANONYMOUS or POST_TRADE). An
-- instrument's own values live in market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_anonymization_strategy VARCHAR(32);
ALTER TABLE market_instrument_groups ADD COLUMN rfq_anonymization_min_dealers INT;
