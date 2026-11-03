-- T-0311 (RQ-11): each firm's RFQ dealer relationships on the JDBC source, as
-- market.firms[*].rfq-dealer-firms gives them in the settings: one row per requester firm and a
-- dealer firm its sessions may ask. A firm with no rows may ask any dealer. Read at start-up
-- (RfqDealerRelationships); operators fill it; nothing writes it.

CREATE TABLE IF NOT EXISTS market_firm_rfq_dealer_firms (
    firm_id         INTEGER NOT NULL,
    dealer_firm_id  INTEGER NOT NULL,
    PRIMARY KEY (firm_id, dealer_firm_id)
);
