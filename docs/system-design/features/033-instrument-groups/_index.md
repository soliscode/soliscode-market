# Feature 033 — Instrument Groups

An intermediate configuration layer between venue-wide defaults and per-instrument overrides. Each instrument is assigned to exactly one group; the group carries shared configuration (trading schedule, RFQ dealer allowlists, RFQ quote-window, price band parameters, risk limits, session-type eligibility). Override resolution: instrument → group → venue.

The service follows the established `SystemConfigService` / `MembershipService` / `InstrumentService` infrastructure (ADR 015): typed-key validation at ingress, sequencer command log for cross-process propagation, overlay-on-baseline reads, listener notification on the command-drain thread. Group definitions and instrument-to-group assignments are mutable intra-day in all topologies (A in-process, B multi-process single-host, C multi-machine including distributed RFQ engines) without process restart.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules, acceptance criteria, configuration, edge cases |
| [design.md](design.md) | Domain model, API contracts, propagation, override resolution, integration with existing services |

**Dependencies (this feature is a prerequisite for):**
- T-0012 — RFQ per-instrument quote-window override (currently blocked)
- F-016 per-group trading schedules (today's per-instrument override mechanism)
- F-018 per-group risk limits (currently per-firm/per-account only)

**Architectural origin:** [`architecture.md §8 OD-1`](../../system/architecture.md) (Operational Debt item OD-1, "Instrument Groups").
