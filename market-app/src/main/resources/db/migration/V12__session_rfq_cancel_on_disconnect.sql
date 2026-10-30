-- T-0303 (Feature 011 Rule DC-2): whether a session's RFQ quotes are withdrawn when it disconnects.
-- Every session stored before this migration has them withdrawn, the default.
ALTER TABLE market_sessions ADD COLUMN rfq_cancel_on_disconnect BOOLEAN DEFAULT TRUE NOT NULL;
