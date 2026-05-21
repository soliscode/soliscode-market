-- V3__add_firm_config.sql
-- Adds the firm configuration table for per-firm risk limits.

CREATE TABLE market_firm_config (
    firm_id    VARCHAR(64)   NOT NULL,
    config_key VARCHAR(64)   NOT NULL,
    value      VARCHAR(255)  NOT NULL,
    PRIMARY KEY (firm_id, config_key)
);
-- Supported config_key values:
--   max-firm-open-exposure   (long)    Per-firm aggregate open exposure cap (N-2F)
--   max-orders-per-second    (integer) Per-firm message rate limit (R-1F)
--   max-order-notional       (long)    Per-firm per-order notional cap (N-1, RF-N-1D)
