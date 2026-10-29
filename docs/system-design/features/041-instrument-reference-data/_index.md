# Feature 041 — Instrument Reference Data and Discovery

Each instrument may carry a reference block (security type, security id and its source, coupon, maturity and issue dates, currency), so that bonds such as U.S. Treasuries can be defined by CUSIP and traded by it. Clients name an instrument by Symbol (55) or by SecurityID (48) and SecurityIDSource (22); every outbound message carries the Instrument component; and a client discovers the venue's instruments, with each one's tick, through SecurityListRequest and SecurityDefinitionRequest. With the JDBC config source, instrument edits are stored in the database and survive a restart.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules, acceptance criteria, configuration, edge cases |
| [design.md](design.md) | Domain model, wire mapping, discovery messages, JDBC store |

**Origin:** T-0294, from the simulator's U.S. Treasury survey of release 0.1.23 (items 1 and 6).

**Depends on:** ADR 046 (prices to 9 decimals, T-0290), T-0296 (the JDBC source works).
