# docs/features/016-market-phases-auctions/

Market phases and auctions: full trading day lifecycle, pluggable auction strategy, volatility circuit breaker, configurable post-close mode.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | 10-state trading state machine; Phase Rules PH-1..PH-9; Auction Rules AU-1..AU-5; Circuit Breaker Rules CB-1..CB-2; order type compatibility table (12 rows); edge cases (12 cases); 42 acceptance criteria (AC-MP-01..42) |
| [design.md](design.md) | Scope; derivation Q&A (16 rows); implementation approach (9 components + 1 pluggable interface); threading model; interaction with Features 001, 004, 006, 007, 008; YAML and JDBC config |
| [tasks.md](tasks.md) | Implementation task list |
| [progress.md](progress.md) | Current implementation status |
