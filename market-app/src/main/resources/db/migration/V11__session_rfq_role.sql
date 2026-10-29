-- T-0301 (Feature 011 Rule RF-PR): what a session may do in RFQ: REQUESTER, DEALER or BOTH.
-- Every session stored before this migration may do either, as before.
ALTER TABLE market_sessions ADD COLUMN rfq_role VARCHAR(16) DEFAULT 'BOTH' NOT NULL;
