# docs/features/004-pre-trade-checks/

Pre-trade validation: 29-step check pipeline covering price, quantity, timing, risk limits, participant controls, and regulatory checks applied before order entry.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Validation order (29 steps), Price Rules P-1..P-4, P-AGG-1, P-PEG-1..P-PEG-4, Quantity Rules Q-1..Q-5, Date/Time Rules T-1..T-4, TM-1, Instrument State Rules I-1..I-2, Account/Participant Rules A-1..A-2, Duplicate Rule D-1, Rate/Capacity Rules R-1..R-2 (R-1F removed, T-0375), Notional/Risk Rules N-1..N-4, N-2F, Order Consistency Rule C-1, Short Sell Rules SS-1..SS-2, Wash Trade Rule WT-1, RFQ Rules RF-1..RF-6, RF-N-1..RF-N-4, RF-WT-1, TimeInForce lifecycle, cancel/replace re-validation table, Rule-to-OrdRejReason Mapping, OrdRejReason Reference table, edge cases, known limitations (N-3, N-4, SS-2, A-1, N-1), 162 acceptance criteria |
| [design.md](design.md) | Scope, supported TimeInForce values, derivation Q&A (17 rows), implementation approach (16 components) |
