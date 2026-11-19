-- T-0439 (Feature 042 Rule SET-1): the wire protocol a session logs on with: FIX, on the order-entry
-- FIX port, or FIXP, on the binary order-entry port. Every session stored before this migration is a
-- FIX session, the default.
ALTER TABLE market_sessions ADD COLUMN protocol VARCHAR(8) DEFAULT 'FIX' NOT NULL;
