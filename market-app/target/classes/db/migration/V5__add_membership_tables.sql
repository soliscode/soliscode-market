-- V5__add_membership_tables.sql
-- Feature 031 Phase 3b.2-deferred: authoritative SQL snapshot of firm and
-- account entity state. The admin broadcast log is the durable source of
-- truth; `MembershipJdbcDualWriter` asynchronously projects mutations into
-- these tables for external-query use (admin UI, reports, ops dashboards).
--
-- Log-first contract: a broadcast-log append can succeed while the JDBC
-- write is in-flight. External tools querying these tables may briefly see
-- stale state after a mutation. Live processes read through the overlay
-- and are unaffected.

CREATE TABLE market_firms (
    firm_id            INT          PRIMARY KEY,
    name               VARCHAR(128) NOT NULL,
    smp_enabled        BOOLEAN      NOT NULL,
    suspended          BOOLEAN      NOT NULL,
    created_at_nanos   BIGINT       NOT NULL,
    updated_at_nanos   BIGINT       NOT NULL
);

CREATE TABLE market_accounts (
    account_id              INT          PRIMARY KEY,
    firm_id                 INT          NOT NULL,
    name                    VARCHAR(128) NOT NULL,
    closed                  BOOLEAN      NOT NULL,
    max_order_notional      BIGINT       NOT NULL DEFAULT 0,
    max_open_exposure       BIGINT       NOT NULL DEFAULT 0,
    max_net_long_position   BIGINT       NOT NULL DEFAULT 0,
    max_net_short_position  BIGINT       NOT NULL DEFAULT 0,
    max_gross_position      BIGINT       NOT NULL DEFAULT 0,
    max_daily_qty           BIGINT       NOT NULL DEFAULT 0,
    max_daily_notional      BIGINT       NOT NULL DEFAULT 0,
    created_at_nanos        BIGINT       NOT NULL,
    updated_at_nanos        BIGINT       NOT NULL
);

CREATE INDEX idx_market_accounts_firm ON market_accounts (firm_id);
CREATE UNIQUE INDEX uq_market_accounts_name ON market_accounts (name);
