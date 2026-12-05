-- T-0522 (ADR 057, section 5): the gateway that serves a session, the producer id of that gateway
-- on a matching cluster. Every session stored before this migration is gateway 1's, the default. A
-- removed session's row keeps it, so that its client CompID cannot come back on another gateway.
ALTER TABLE market_sessions ADD COLUMN gateway INTEGER DEFAULT 1 NOT NULL;
