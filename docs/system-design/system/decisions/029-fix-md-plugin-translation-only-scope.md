# Decision 029 — FIX MD Plugin SPI is translation-only

## Decision

The FIX market-data plugin SPI introduced by Feature 038 is **translation-only**. A FIX MD plugin owns dialect-specific message construction — outbound body encoders, the inbound dialect-extension parser, and the dialect-correct `35=Y` reject encoder — and nothing else. The platform retains ownership of the FIX session layer, the subscription registry, entitlement checks, the per-session framing step, the writer pool, and admin-event delivery.

## Consequences

- A single QFJ acceptor (Feature 005) serves sessions for every loaded plugin; no plugin owns its own port, acceptor, or session lifecycle (FMP-4, EXT-7, MIG-3).
- The shared `SubscriptionRegistry` (SUB-1) is platform-owned. Plugins attach plugin-local extension state via an opaque slot (SUB-2) but do not maintain their own subscription registry.
- Cross-cutting concerns (kill switch, halt broadcast, admin queries, entitlement checks) are implemented once in the platform and apply uniformly across all plugins.
- The plugin SPI surface is small: identity (`formatId`, `schemaVersion`, optional `extendsBase`, `beginString`, optional `applVerId`), lifecycle (`start`, `stop`), dictionary source, five outbound body encoders, one per-session framer, two inbound dialect hooks.
- Adding a new FIX dialect requires no changes to `market-session`, `market-matching`, `market-sequencer`, or `market-app` — only a new plugin jar (NFR N-08).
- The plugin author does not learn QFJ, the matching-layer event taxonomy, or the venue's session machinery; they learn the SPI contract and the FIX wire format for their dialect.

## Rationale

Three alternative scopes were considered and rejected:

- **Full endpoint** (plugin owns acceptor, port, sessions, encoder) — duplicates F-005's session machinery and the F-026 entitlement model per plugin. Each new dialect would re-implement Logon, heartbeat, sequence-number management, and authorization checks. Operationally untenable.
- **Hybrid** (plugin owns dialect-specific subscription semantics; platform owns session machinery) — splits responsibility for subscription state across plugin and platform, requiring a synchronization protocol. The shared-registry view needed by cross-cutting features (kill switch, halt) becomes a multi-source merge.
- **Translation-only** (this decision) — confines plugin authorship to the dialect surface and lets the platform's existing F-005 + F-026 + F-026-entitlement infrastructure serve every plugin uniformly.

Industry precedent supports translation-only: QuickFIX/J's `Application` callback model, Onixs FIX Engine's dialect adapters, and B2BITS FIX Engine's encoder plugins all place dialect concerns in the application layer and keep session concerns in the engine. CME iLink and NYSE Pillar similarly separate dialect handling from session machinery internally.

The trade-off accepted is that plugins cannot express purely dialect-specific session quirks (e.g., a dialect that requires a non-FIX Logon flow). v1 explicitly does not target such dialects; if one emerges, the v2 SPI could add session-layer hooks without breaking translation-only plugins.

## Implementation

- F-038 design §3 derivation notes capture this decision.
- F-038 design §4 defines the SPI surface. §4.7 lists what the SPI does NOT contain (no session lifecycle, no registry ownership, no transport binding, no outbound validation).
- F-038 requirements FMP-4, EXT-7, MIG-3 codify the constraint as testable rules; AC-2 verifies plugin discovery via `ServiceLoader` without session ownership.

## Related

- Decision 030 — Two parallel SPIs for SBE and FIX MD.
- Decision 031 — FIX MD strangler-fig migration via body-encoder cut.
- Feature 005 — FIX Session (owns session machinery).
- Feature 026 — Incremental Market Data (owns entitlement, framing, writer pool).
- Feature 037 — SBE Market Data Feed (the SBE-side plugin SPI, with deliberately different scope).
