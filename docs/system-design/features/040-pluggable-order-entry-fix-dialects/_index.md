# Feature 040 — Pluggable Order-Entry FIX Dialects

The order-entry / session-layer analogue of F-038: a plugin SPI for the venue's
**order-entry** FIX path, supporting FIX 4.2, FIX 4.4, and FIXT.1.1 / FIX 5.0 SP2,
each loaded at boot via `ServiceLoader` and bound to a session at Logon by the
same `SessionDialectResolver` the market-data path uses. Unlike the outbound-only
MD SPI, the order-entry SPI is **bidirectional** (decode `35=D/F/G/q`, encode
`35=8/9/j`). The reference FIX 4.4 plugin strangler-fig-replaces the current
`ArtioFixTranslator` / `ArtioExecutionReportBuilder` path with wire-diff parity.
Resolves the order-entry FIXT.1.1 deferral from ADR-034.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules (OEP, DEC, ENC, NEG, CAP, MIG, MOD) + acceptance criteria mapped to the implementation tasks |
| [design.md](design.md) | Codec strategy, bidirectional SPI shape, inbound/outbound flow, negotiation reuse, dialect set + capabilities, strangler-fig plan, module layout, threading |

## Key decision (ADR-036)

**Raw plugin-emitted bytes + OTF inbound decode, not per-dialect Artio
application-codec generation.** The order-entry inbound is already an OTF tag-walk
(only outbound used a generated codec), so raw bytes sidestep the exact Artio FIX
5.0 app-codec cost driver ADR-034 cited, keep each dialect a self-contained jar
(N-08), and match the proven MD path. The session/transport layer stays on Artio's
FIX/FIXT session codecs; only application messages are plugin-owned (same split as
ADR-034). The SPI is translation-only (ADR-029): plugins own tag numbers +
wire-value↔domain-enum mappings + price scale; the platform keeps `MatchingCommand`
construction, `PreTradeValidator`, `OrderContextStore`, framing, and dispatch.

## What this feature delivers

- **Bidirectional plugin SPI** (`OeFixFormatPlugin`) for declaring identity
  (`formatId`/`schemaVersion`/`beginString`/optional `applVerId`), an OTF inbound
  decode to dialect-agnostic flyweight views, raw-byte outbound encode of
  `ExecutionReport`/`OrderCancelReject`/`BusinessMessageReject`, and dialect
  capabilities.
- **Per-session dialect negotiation** reusing `SessionDialectResolver` (DIA-2..5)
  + `SessionLayerFeature`; an order-entry Logon `AuthenticationStrategy` composing
  password auth with dialect resolution; per-session codec binding that removes the
  hardcoded `FIX.4.4` literals.
- **FIX 4.4 strangler-fig** (ADR-031 discipline): the live path re-expressed as
  `fix.4.4.oe.standard` with byte-for-byte wire parity (outbound moves from the
  generated `ExecutionReport` encoder to raw bytes — the one real change).
- **Two new dialects**: `fix.5.0sp2.oe.standard` (FIXT.1.1 / FIX 5.0 SP2 — the
  ADR-034 deferral) and `fix.4.2.oe.standard` (older clients; capability-gated
  version deltas).
- **N-08 isolation**: a new order-entry dialect is a new jar + `ServiceLoader`
  descriptor + config mapping — no changes to `market-matching`,
  `market-sequencer`, or the platform session machinery.

## Implementation tasks

- **T-0179** (this design + ADR-036) — *in progress*
- **T-0180** — SPI + registry + FIX 4.4 reference plugin (strangler-fig) — blocked by T-0179
- **T-0181** — order-entry dialect negotiation + per-session codec selection — blocked by T-0180
- **T-0182** — FIX 5.0 SP2 / FIXT.1.1 order-entry dialect — *built* (design §6.2, ADR 052)
- **T-0183** — FIX 4.2 order-entry dialect — blocked by T-0181
