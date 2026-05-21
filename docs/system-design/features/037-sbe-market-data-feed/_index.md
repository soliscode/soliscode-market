# Feature 037 — SBE Market Data Feed

A pluggable SBE-based market-data subsystem that ships a tier-1-grade default feed (Aeron UDP multicast + TCP retransmission) and an SPI for shipping alternative wire formats — both for in-tree variants (BBO, trades-only) and for third-party plugins loaded via Java `ServiceLoader` when the platform is embedded as a library.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules (PLG, WIR, XPT, REC, CTL, AB, CHN, CO) + acceptance criteria across phases 1–3 |
| [design.md](design.md) | Plugin SPI, default SBE schema, Aeron + TCP transports, recovery model, control-plane SPI, A/B feed architecture, channel × instrument mapping, coexistence with Feature 026's FIX MD path, performance targets, test strategy |

## Tier-1 baseline this feature targets

The default plugin shipped by this feature matches the wire model used by every tier-1 equity venue we surveyed in T-0097 (Nasdaq ITCH 5.0, CME MDP 3.0, NYSE Pillar/XDP, LSE MITCH, Eurex T7 EMDI):

- **UDP multicast for live delivery** with **TCP for gap recovery + a separate snapshot-refresh multicast** (CME pattern).
- **SBE wire format** with `templateId` + `schemaVersion` in the message header; v1 and v2 coexist on the same channel for rolling client migration.
- **A/B feed pairs** on independent multicast groups so subscribers arbitrate on first-arrival.
- **Comprehensive event scope**: book updates (snapshot + incremental) + trade prints + security state (halt, suspend, resume, auction phases) in one feed.
- **FIX control plane** for entitlements + subscribe (matches CME iLink, NYSE Pillar control planes).

## Coexistence with Feature 026

The existing FIX MD acceptor (`MarketDataFIXAcceptor`, Feature 026) stays as a separate subsystem — the SBE feed runs alongside it, not as a replacement. Subscribers pick which feed they want at session-establishment time. No shared code path between FIX MD and SBE MD on the wire side; both consume the same matching-layer `BookChanged` / `BookDelta` events upstream.

## Extensibility

Third-party projects embedding this platform as a library can ship their own MD format plugins (e.g., to match a regional venue's wire format, or to encode the venue's events for a proprietary downstream system) by implementing `MdSbeFormatPlugin` and dropping the jar on the classpath with a `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin` entry. The plugin owns its wire schema, its transport binding (multicast group / TCP listener), and its encoder/decoder factories. The platform's own default plugin uses the same SPI (registered via a Spring bridge for DI convenience).

## Status

Design landed 2026-05-17 under T-0098 (umbrella task — design + Phase 1 MVP). Phase 2 (A/B + snapshot/retransmission) tracked under T-0099. Phase 3 (TCP fallback + REST control + sharded channels) tracked under T-0100.

**Cross-cutting impact:**
- New SBE schema + plugin SPI + Aeron transport code in `market-marketdata` (extends in-place, not a new module).
- New runtime dependency on Aeron (already present for HA via Feature 012, but extended to the MD subsystem).
- Reuses `BookChanged` / `BookDelta` event types from the matching layer — no new matching-side code.
- Reuses existing FIX session machinery (Feature 026, Feature 014) for the in-tree default control-plane plugin.
- New retransmission service (TCP listener + replay buffer) added to the MD subsystem.

**Origin:** dev-hardware perf measurement campaign (T-0097, T-0073) sized this venue against tier-1 external references and surfaced that the FIX MD path's Rule-IMD-08 slot-drain floor (~5–10 ms p50) is ~10× wider than binary-multicast venues. F-037 is the path to closing that gap.

## Related

- [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) — the existing FIX MD subsystem that stays running alongside.
- [Feature 012 — Matching-layer Failover](../012-matching-failover/_index.md) — Aeron HA dependency already in the stack.
- T-0097 (closed) — `MarketDataLatencyIT`, external-reference table in `performance-targets.md §4.5`.
- T-0073 (closed) — dev-B port + scaling measurements; revealed the slot-drain floor that F-037 is sized against.
- ADR — to file alongside this feature ("SBE MD as a pluggable multi-format subsystem") capturing the tier-1 transport + plugin-SPI commitments.

**Out of scope:**
- Replacement of Feature 026's FIX MD path — out by design.
- Inter-venue MD aggregation (consuming external venues' SBE feeds) — separate problem.
- Order-by-order book (Nasdaq ITCH / Eurex EOBI granularity) — v1 ships level-aggregated; order-by-order is a future schema extension.
