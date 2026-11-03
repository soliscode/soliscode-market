-- V13__group_rfq_dealers_per_request.sql
-- T-0311 (RQ-11): a group's RFQ dealers-per-request bounds, two group-able fields (Feature 033)
-- that `InstrumentGroupJdbcDualWriter` projects with the rest of the group. NULL means no
-- override at the group tier: the resolver falls through to market.rfq.dealers-per-request.min
-- and .max. An instrument's own bounds live in market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_dealers_per_request_min INT;
ALTER TABLE market_instrument_groups ADD COLUMN rfq_dealers_per_request_max INT;
