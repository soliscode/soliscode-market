-- V18__group_rfq_dealer_feedback.sql
-- T-0314 (RQ-14): a group's RFQ dealer-feedback level, what the losing dealers of its instruments'
-- RFQs learn, a group-able field (Feature 033) that `InstrumentGroupJdbcDualWriter` projects with the
-- rest of the group. NULL means no override at the group tier: the resolver falls through to
-- market.rfq.dealer-feedback. The level is its name (NONE, TRADED_AWAY, COVER or BEST). An
-- instrument's own level lives in market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_dealer_feedback VARCHAR(32);
