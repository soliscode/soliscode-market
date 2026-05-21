-- V6__add_sessions_table.sql
-- Feature 031 Phase 4.4: authoritative SQL snapshot of session entity state.
-- The admin broadcast log is the durable source of truth; `MembershipJdbcDualWriter`
-- asynchronously projects mutations into this table for external-query use.
--
-- `removed` tracks soft-delete: sessions are never physically deleted.
-- `allowed_instrument_ids` stores a comma-separated list of integer instrument IDs;
-- empty string means all instruments are permitted.

CREATE TABLE market_sessions (
    sender_comp_id         VARCHAR(64)   NOT NULL,
    target_comp_id         VARCHAR(64)   NOT NULL,
    firm_id                INT           NOT NULL,
    session_type           VARCHAR(32)   NOT NULL,
    allowed_instrument_ids VARCHAR(1024) NOT NULL DEFAULT '',
    cancel_on_disconnect   BOOLEAN       NOT NULL,
    removed                BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at_nanos       BIGINT        NOT NULL,
    updated_at_nanos       BIGINT        NOT NULL,
    PRIMARY KEY (sender_comp_id, target_comp_id)
);

CREATE INDEX idx_market_sessions_firm ON market_sessions (firm_id);
