# docs/features/011-rfq-engine/

RFQ (Request-for-Quote) engine: multi-dealer and single-dealer workflows with pluggable window strategy, quote selection, and anonymization.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | FIX 4.4 protocol version; trading modes (ORDER/RFQ/BOTH); participant roles (REQUESTER/DEALER/BOTH); RFQ and per-dealer quote lifecycle states; 4 quote window strategies (W-1..W-4); quote submission rules including PASS and ValidUntilTime (Q-S-1..Q-S-6); quote type rules for Indicative vs. Tradeable (QT-1..QT-2); selection and presentation (QP-1..QP-3); trade execution including DONE_AWAY, Requester PASS, and COVER (TE-1..TE-7); negotiation; market data publication (MD-1..MD-3); edge cases; 108 acceptance criteria (AC-RFQ-01..99 plus AC-RFQ-13a, 13b, 29a, 29b, 54a, 55a, 55b, 89a, 89b) |
| [design.md](design.md) | Scope; derivation Q&A (20 rows including FIX version, QuoteType, PASS, ValidUntilTime, DONE_AWAY, COVER); RfqCommand/RfqEvent flow diagram; implementation approach (14 components including QuoteTypeEnforcer + 3 pluggable interfaces); YAML and JDBC config |
| [roadmap.md](roadmap.md) | RFQ roadmap (T-0299): where RFQ stands, the core and the extensions needed to mimic most RFQ markets, in phases RQ-0 to RQ-33, with the simulator's part in each |
| [research/](research/) | Dated research notes behind the roadmap: the RFQ market survey and the code audit of 2026-10-29 |
