-- V2__add_reference_prices.sql
-- Adds the reference prices table for session-layer price reference persistence.

CREATE TABLE market_reference_prices (
    instrument_id      INTEGER     NOT NULL PRIMARY KEY REFERENCES market_instruments(id),
    clob_last_px       BIGINT      NOT NULL,
    rfq_last_px        BIGINT,
    last_update_source VARCHAR(4)  NOT NULL,  -- 'CLOB' or 'RFQ'
    updated_at         TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
