-- V21__group_rfq_quote_life.sql
-- T-0361: whether a quote on a group's instruments may stay good after the RFQ's quoting closes
-- (PAST_CLOSE or END_AT_CLOSE), a group-able field (Feature 033) that `InstrumentGroupJdbcDualWriter`
-- projects with the rest of the group. NULL means no override at the group tier: the resolver falls
-- through to market.rfq.quote-life. An instrument's own setting lives in
-- market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_quote_life VARCHAR(32);
