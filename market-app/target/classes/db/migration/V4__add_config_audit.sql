-- V4__add_config_audit.sql
-- Feature 031 Phase 3: audit trail for runtime configuration mutations.
--
-- The admin broadcast log is the authoritative record of every config
-- change; this table is an async projection maintained by
-- ConfigAuditProjector for fast SQL queries ("who changed X and when").
--
-- Rows are append-only. Each row represents one entry in one
-- applyAll/set/reset broadcast record; a batch writes N rows sharing
-- correlation_id.

CREATE TABLE market_config_audit (
    id              BIGSERIAL   PRIMARY KEY,
    correlation_id  BIGINT      NOT NULL,
    command_type    SMALLINT    NOT NULL,
    key_name        VARCHAR(255) NOT NULL,
    type_tag        SMALLINT    NOT NULL,
    value_text      VARCHAR(1000),
    principal_name  VARCHAR(128),
    principal_roles VARCHAR(512),
    reason          VARCHAR(512),
    wall_clock_nanos BIGINT     NOT NULL,
    recorded_at     TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_config_audit_key ON market_config_audit (key_name, id);
CREATE INDEX idx_config_audit_corr ON market_config_audit (correlation_id);
