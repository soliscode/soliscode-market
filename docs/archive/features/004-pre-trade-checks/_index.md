# docs/features/004-pre-trade-checks/

Pre-trade validation: 25-step check pipeline covering price, quantity, timing, risk limits, participant controls, and regulatory checks applied before order entry.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Validation order (25 steps), Price Rules P-1..P-3, Quantity Rules Q-1..Q-3, Date/Time Rules T-1..T-4, Instrument State Rules I-1..I-2, Account/Participant Rules A-1..A-2, Duplicate Rule D-1, Rate/Capacity Rules R-1..R-2, Notional/Risk Rules N-1..N-4, Order Consistency Rule C-1, Short Sell Rules SS-1..SS-2, Wash Trade Rule WT-1, TimeInForce lifecycle, cancel/replace re-validation table, edge cases, 100 acceptance criteria |
| [design.md](design.md) | Scope, supported TimeInForce values, derivation Q&A (16 rows), implementation approach (14 components) |
| [tasks.md](tasks.md) | Implementation task list |
| [progress.md](progress.md) | Current implementation status |
