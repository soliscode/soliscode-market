-- V8__price_scale_9.sql
-- T-0290 (ADR 046): prices are held at a scale of 10^9 (9 decimals), no longer 10^4.
--
-- The reference prices (the previous close MOO orders count at) are migrated, not dropped:
-- each is multiplied by 10^5. The scale is recorded, so a later change can tell.

UPDATE market_reference_prices
   SET clob_last_px = clob_last_px * 100000,
       rfq_last_px  = rfq_last_px * 100000;

CREATE TABLE market_price_scale (
    decimals INTEGER NOT NULL
);
INSERT INTO market_price_scale (decimals) VALUES (9);

-- A tick of $2.15 or more does not fit an INTEGER at 10^9. The table is read by no code today.
ALTER TABLE market_instruments ALTER COLUMN tick_size SET DATA TYPE BIGINT;
