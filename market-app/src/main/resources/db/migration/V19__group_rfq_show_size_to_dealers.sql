-- V19__group_rfq_show_size_to_dealers.sql
-- T-0312 (RQ-12): whether the RFQ invitations of a group's instruments carry the requested size, a
-- group-able field (Feature 033) that `InstrumentGroupJdbcDualWriter` projects with the rest of the
-- group. NULL means no override at the group tier: the resolver falls through to
-- market.rfq.show-size-to-dealers. An instrument's own setting lives in
-- market_instruments.instrument_json (V10).

ALTER TABLE market_instrument_groups ADD COLUMN rfq_show_size_to_dealers BOOLEAN;
