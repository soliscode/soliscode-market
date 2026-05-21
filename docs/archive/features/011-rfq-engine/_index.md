# docs/features/011-rfq-engine/

RFQ (Request-for-Quote) engine: multi-dealer and single-dealer workflows with pluggable window strategy, quote selection, and anonymization.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | FIX 4.4 protocol version; trading modes (ORDER/RFQ/BOTH); participant roles (REQUESTER/DEALER/BOTH); RFQ and per-dealer quote lifecycle states; 4 quote window strategies (W-1..W-4); quote submission rules including PASS and ValidUntilTime (Q-S-1..Q-S-6); quote type rules for Indicative vs. Tradeable (QT-1..QT-2); selection and presentation (QP-1..QP-3); trade execution including DONE_AWAY, Requester PASS, and COVER (TE-1..TE-7); negotiation; market data publication (MD-1..MD-3); edge cases; 58 acceptance criteria |
| [design.md](design.md) | Scope; derivation Q&A (16 rows including FIX version, QuoteType, PASS, ValidUntilTime, DONE_AWAY, COVER); RfqCommand/RfqEvent flow diagram; implementation approach (12 components + 3 pluggable interfaces); YAML and JDBC config |
| [tasks.md](tasks.md) | Implementation task list |
| [progress.md](progress.md) | Current implementation status |
