# Decision 031 — QuickFIX/J → Artio migration plan

**Status: ACCEPTED 2026-05-21.** Supersedes ADR 024 (which deferred this migration). Implementation tracked under T-0119 → T-0124.

## Decision

Migrate the venue's FIX engine from QuickFIX/J (QFJ) to Real Logic's [Artio](https://github.com/real-logic/artio) over two phases:

- **Phase 1** — Market-data layer first (T-0120 → T-0121 → T-0122). Lowest blast radius (one acceptor, simplest message types, no order-entry impact); best perf proof point (the latency target lives on this path). On T-0121 close, `MarketDataLatencyIT` p99 snapshot-rtt must land in the **1 ms band** (with **200 µs stretch goal** — the binary-venue anchor in `performance-targets.md §4.5`).
- **Phase 2** — Session layer all-at-once (T-0123 → T-0124). Order Entry, Admin, and DropCopy acceptors migrate together per ADR-024 §"Why big-bang, not gradual" — splitting them out preserves the dual-engine problem after Phase 2 lands. HA-topology smoke test is the Phase 2 closure gate.

Total estimated effort: ~21–28 focused sessions (consistent with ADR-024's 19–25-week guidance).

## Context

ADR 024 deferred this migration in 2026-05-11 after T-0037's findings (the dominant latency contributor was JIT compilation tail, not QFJ). The deferral held until 2026-05-21 when:

1. **HA topology trigger fired.** A committed warm-standby availability requirement was accepted. QFJ structurally precludes a clean warm-standby topology (`FileStore` single-writer, no `Application` session-handoff protocol, brittle seq-num reconciliation on takeover — see ADR-024 §"HA-topology axis" for the full analysis). Artio's Library/Engine split + Aeron Archive enables warm standby as a documented topology.
2. **Latency anchor reinforced the case.** `performance-targets.md §4.5` documents a binary-venue 50–200 µs p99 anchor. T-0113's wake-on-pending cut snapshot-rtt p99 from 15.671 ms to 3.195 ms (tier-1 1–3 ms band), but the binary-venue floor below that is mostly QFJ-internal cost (`Session.send → Message.toString → checksum → socket write`, per-send `SessionID` allocation, `52=SendingTime` string formatting). T-0115 was filed to shave the QFJ send path but is now deprioritised — the Artio path reaches the binary-venue anchor natively rather than via custom patches.

The two triggers reinforce each other. Either alone would have justified migration; both together make the case unambiguous.

### What's in scope

The four QFJ acceptors and everything they touch:
- `MarketAcceptor` (Order Entry) — `market-session`
- `MarketDataFIXAcceptor` (Market Data) — `market-marketdata`
- `DropCopyFIXAcceptor` (Drop Copy) — `market-session`
- `AdminFIXHandler` (Admin) — `market-admin`

Plus everything that imports `quickfix.*` today (215 files / ~53 k LoC; per-module breakdown in ADR-024's 2026-05-21 update).

### What's out of scope

- The matching layer's allocation-free hot path (already FIX-engine-independent — see ADR 002).
- SBE/Aeron MD plugins (F-037) — unchanged.
- Chronicle Queue command log + audit (ADR 005) — unchanged.

## Sequencing decision — phased, not pure big-bang

ADR-024 §"Why big-bang, not gradual" warned against gradual migration. That warning is specifically about **permanent partial migration** (keeping QFJ for some acceptors forever via a `FixEngine` SPI abstraction). The Phase 1/Phase 2 split here is **not** that. It's sequential big-bang:

- The whole project ends with zero QFJ references (T-0124).
- The two phases are sequenced for risk management — validate the Artio perf claim on the smaller MD surface before committing the larger session-layer rewrite.
- Phase 2 (session layer) migrates OE + Admin + DropCopy **together**, in one task (T-0123), per ADR-024's guidance that splitting them out is the trap.

The risk to avoid: letting "Phase 1 worked, who needs Phase 2?" become institutional inertia. T-0123 must have a committed close date when T-0121 lands. Operating two FIX engines (QFJ session-layer + Artio MD-layer) is acceptable for the migration window — typically weeks, not quarters.

## Resolved open questions

### Q1 — Single Artio engine vs. per-role engines

**Decision: single Artio engine, four FIX session configurations.**

All four acceptors live in the same JVM today. "Blast-radius isolation" between engines requires separate JVMs — a JVM crash takes all four engines down regardless. Running one engine simplifies operations (one process to monitor, one log stream, one set of metrics, one Aeron Media Driver). Per-role engines would buy nothing real.

Trade-off: A misbehaving session in one role (e.g., a slow MD subscriber) could conceptually affect another role's outbound queue if the engine pool is shared. Mitigation: Artio's per-session outbound buffer model + Aeron's back-pressure semantics naturally isolate slow subscribers; the engine itself is non-blocking. If we observe cross-role interference in operation, splitting becomes a follow-up task — but the default is one engine.

### Q2 — Persistence: in-memory vs. file-backed

**Decision: in-memory `EngineConfiguration` for T-0121 (Phase 1 MD); Aeron Archive deferred to T-0123 (Phase 2 session).**

Today we use QFJ's `MemoryStoreFactory` — seq-nums and session state live in-memory; durable state lives in Chronicle Queue (command log + audit). T-0121 mirrors this exactly: in-memory Artio store; no behavior change vs. QFJ today.

The warm-standby work in T-0123 requires Aeron Archive for replicated seq-num state across nodes. The persistence mode flip happens there, not in T-0121. This keeps T-0121 a clean "swap engine, validate perf" deliverable; Archive comes in only when its HA value is needed.

### Q3 — HA-topology specifics

**Decision: Path A (relay-channel-driven standby) for T-0121; Path B (Artio Library/Engine handoff with Aeron Archive) deferred to T-0123.**

- **Path A** — the standby Artio engine consumes the matching event log via the existing relay channel (Chronicle/Aeron) just like the current QFJ standby does. Participant TCP connection is **not** preserved across failover; participants reconnect (just like today). T-0121 ships Path A — same failover behavior as today, but with Artio on the wire.
- **Path B** — the venue runs Artio Engine on the active node; the standby has a Library client consuming session state via Aeron Archive replication. On failover, an OS-level virtual-IP failover preserves the participant TCP connection and the standby Library acquires the session. Zero participant reconnect.

T-0123 designs and ships Path B. The HA-topology smoke test (sub-second RTO under primary kill, no participant reconnect) is T-0123's closure gate.

### Q4 — Wire-byte parity

**Decision: field-level parity, not exact byte parity.**

Same fields with same values in standard FIX-header positions. Outbound message order follows FIX standard-header rules; Artio's default emit order is compliant. `52=SendingTime` precision stays milliseconds (matches today's QFJ output).

The existing `Fix44StandardPluginWireParityTest` (which checked F-026 against F-038 within QFJ) **retires** as part of T-0121. Its strangler-fig job is done; under Artio it would be comparing an Artio encoder against a QFJ baseline, which has no ongoing value once the migration is irreversible.

Participants validate by FIX field, not byte checksum. No customer-facing parity requirement is broken by accepting small field-order differences within FIX-compliant emit rules.

## Appendix — F-038 plugin contract preservation

Anyone reading "Artio uses build-time codegen" should be able to see immediately that **external plugin authors do not need their own Artio codegen pipeline.** The F-038 `MdFixFormatPlugin` SPI was deliberately built around plugin-produces-wire-bytes-out / plugin-parses-custom-tags-in — both directions sidestep Artio's compile-time codegen.

### What stays / what simplifies / what's net new

| Capability | QFJ today | Artio after migration |
|---|---|---|
| Plugin ships custom dictionary in its jar | runtime-parsed by QFJ | kept as validation reference; no codegen needed |
| Plugin emits custom tags on standard messages | supported | supported — bytes-out path unchanged |
| Plugin parses custom tags from standard messages | supported via `parseDialectMdReqExtensions` | supported via same SPI, backed by Artio `OtfFix` buffer walk |
| Plugin introduces a new `MsgType` value | engine work needed | engine work needed (no regression) |
| Runtime full-dictionary value validation | engine-owned | plugin-owned via explicit validation hooks (small loss; not load-bearing today) |
| Plugin discovery via ServiceLoader | supported | supported — unchanged |

### Architectural shape

- **Outbound** sidesteps Artio's codegen entirely. Plugins return raw FIX bytes from `encode*Body(...)`. Artio writes those bytes to its outbound `DirectBuffer` — no decoder involvement. Whatever custom tags the plugin emits (e.g., F-037's SBE control plane tags 10000-10004), Artio transmits.
- **Inbound** standard envelope (Logon / Heartbeat / `35=V`'s standard tags) uses Artio's compile-time-baked FIX 4.4 decoder. Plugin-specific custom tags are walked via Artio's **`OtfFix`** (on-the-fly) decoder through the existing `parseDialectMdReqExtensions` SPI. The contract — "here are the raw inbound bytes, extract your custom tags" — is unchanged.
- Two QFJ-shaped workarounds **retire** as net deletions, not replacements: `frameForSession` (plugin no longer produces the FIX header/trailer — Artio owns framing natively) and the `PreEncodedRaw*Message` family (their job was to bypass QFJ's `Message.toString` allocation; Artio's `Session.trySend(DirectBuffer, ...)` does this natively).

### Multi-dialect support

Artio supports per-session dictionary selection. The pattern we have today — many plugins, one engine, `SessionDialectResolver` chooses the active formatId at logon — maps cleanly: each plugin's `dictionarySource()` becomes one of Artio's compiled-codec sets, and `SessionDialectResolver` still picks per-session.

The one workflow change: each new dialect needs to be in the build-time codegen list, not just dropped in via ServiceLoader at boot. That's a CI requirement (regenerate compiled decoders when adding a dialect), not a capability loss. Plugins for already-known dialects can still drop in at runtime via ServiceLoader.

### The narrow remaining constraint

A plugin can add custom tags to existing message types freely. A plugin **cannot** introduce entirely new `MsgType` values without venue-side Artio engine config — but that's the same constraint QFJ has today (QFJ's `MessageCracker` dispatch is keyed on `MsgType`; unknown types fall through to the catch-all handler). No regression.

## Consequences

### For T-0115 (QFJ writer-thread shave)

T-0115 stays in `## Planned` as a fallback. On T-0121 close:
- **If the perf bar is met** (p99 ≤ 1 ms, stretch p99 ≤ 200 µs) — T-0115 descopes; its goal is met by the Artio path natively.
- **If the perf bar is missed** — T-0115 returns to the critical path; the migration's primary justification weakens and Phase 2 needs re-deliberation before committing.

### For external plugin authors

No required action. Plugins keep working through the migration with one workflow change (dialect codegen at build time, not runtime — see appendix). Documentation update in T-0119's tech-design folder explains the OTF inbound pattern.

### For operators

New runtime dependency: Aeron Media Driver (embedded for dev/test, configurable as external for prod). Operational surface grows by one process — bounded and well-understood (Aeron is mature; Real Logic is the same vendor as SBE which the venue already runs).

Outbound message format unchanged at the field level (Q4 decision). No customer-facing protocol change.

### For developers

The F-038 plugin SPI gets simpler (`frameForSession` retires; `PreEncodedRaw*Message` family deletes). The matching layer is unchanged — the engine migration stops at the FIX boundary.

A `quickfix.*` import in new code becomes a compile-time signal that the developer is reaching into code due to be deleted. T-0119's tech-design folder includes a guide for "where new FIX handlers should live under Artio."

## Rationale

### Why now

ADR-024's three re-open triggers were drafted as a forcing function. Two of them have now fired (HA topology, latency anchor for the binary-venue tier). The asymmetric-investigation argument that justified the original defer no longer applies — we've done the investigation (T-0037), the orthogonal causes are addressed, the residual is QFJ-shaped, and the HA requirement has no QFJ-only path.

### Why phased

Risk management. The migration estimate (19–25 weeks) is a real commitment. Validating the perf claim on Phase 1's smaller surface (21 files in `market-marketdata`) before committing Phase 2's larger surface (49 files in `market-session` + 5 in `market-admin` + 109 in `market-system-tests`) is straightforwardly the right shape. If Phase 1 ships and the perf claim doesn't materialise, Phase 2 needs re-decision — and that re-decision is cheap compared to having shipped the whole thing.

### Why one engine, not four

Per Q1 above. The isolation argument doesn't survive contact with "they all share a JVM today." Don't pay an operational complexity tax for safety we already don't have.

### Why field parity, not byte parity

Per Q4 above. Byte parity isn't a customer requirement; field parity is. The wire-parity test was a strangler-fig artifact and can retire.

## Related

- **ADR 024** — Supersedes. Contains the analysis of what Artio gives us, what it doesn't solve, and the HA-topology axis. Retained as historical record.
- **ADR 002** — Matching concurrency. Unchanged. The matching layer's allocation-free hot path is FIX-engine-independent.
- **ADR 004** — Transport and codec. SBE/JCTools/Aeron already in the stack; adding Artio is incremental from the toolchain perspective.
- **ADR 025** — Session layer process cardinality. Documents the session-layer scale-out path; the HA-topology trigger that activated this ADR is the limit of that path.
- **T-0119** — This ADR is one of T-0119's deliverables. The system-design doc (`docs/system-design/system/artio-migration.md`) and the tech-design folder (`docs/tech-design/artio-migration/`) are the other two.
- **T-0120 / T-0121 / T-0122 / T-0123 / T-0124** — The five implementation tasks this ADR sequences.
- **T-0115** — QFJ writer-thread shave; fallback path; descope/keep decision at T-0121 close.
- **`performance-targets.md §4.5`** — Tier-1 (1–3 ms p99) and binary-venue (50–200 µs p99) anchors that drove the latency reinforcement.
