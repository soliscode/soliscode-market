-- V20__group_rfq_min_quote_size.sql
-- T-0358: the smallest size a quote on a group's instruments may state and an acceptance take, a
-- group-able field (Feature 033) that `InstrumentGroupJdbcDualWriter` projects with the rest of the
-- group. NULL means no override at the group tier: the resolver falls through to
-- market.rfq.min-quote-size. An instrument's own setting lives in
-- market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_min_quote_size BIGINT;
