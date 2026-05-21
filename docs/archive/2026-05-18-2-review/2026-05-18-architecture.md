# Design Review: Architecture — 2026-05-18

> Reviewer: .ai/agents/system-review/architecture-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Layer Isolation / Module placement] F-038 components are not assigned to any module.** The design names `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, and `DictionaryMerger` but never states which Maven module owns them. The architecture mandates that `market-marketdata` owns event dispatch and depth-cache infrastructure; the SBE plugin SPI (F-037) lives there. F-038's analogue dispatcher and registry should live in `market-marketdata` as well, but this is not stated. Without an explicit module assignment the isolation law cannot be verified. The tech-design phase must assign each new component to a module and update the module dependency graph in `build-and-test.md`.

2. **[Threading model / `MdFixEventDispatcher` thread ownership] The dispatcher's thread affinity is described but not formally catalogued.** The design correctly states that `encodeBody` is called on the "matching dispatch thread" and `frameForSession` on "writer threads," but neither the dispatcher nor the writer pool appear in architecture §4's threading model table. The dispatch thread is implicitly the same off-critical-path consumer thread that drives `BookDelta` / `BookChanged` processing in F-026 (the "Market Data Consumer" thread from architecture §4). This assumption must be made explicit; if F-038 shares that thread, the threading model entry for "Market Data Consumer" must be updated to document the additional `encodeBody` work. If F-038 uses a separate thread, it must be added to the catalogue with its input queue, output, and lifecycle.

3. **[Threading model / writer thread lifecycle] The writer thread pool reused from F-026 is not given a lifecycle entry in the context of F-038.** F-026's pending-slot coalesce machinery and writer pool are said to be "untouched," but F-038 adds per-session `frameForSession` calls dispatched to these threads. The shutdown drain sequence (architecture §3.14) must be updated to document that F-038's dispatcher must finish all in-flight `frameForSession` dispatches before writer threads are stopped. Currently §3.14 makes no mention of the FIX MD writer pool drain.

4. **[Threading model / `SubscriptionRegistry` concurrent access] The registry is written by the session (Logon / `35=V`) thread and read by the matching dispatch thread; the concurrency contract is not stated.** Design §4.4 says the `MdFixEventDispatcher` "iterates the shared `SubscriptionRegistry`" while `SessionDialectResolver` (on the QFJ session thread) writes new entries at subscribe time and removes them at unsubscribe. This is a multi-writer / multi-reader scenario across distinct thread pools. The design does not specify whether the registry uses copy-on-write, a concurrent map, a lock, or a SPMC queue. If the registry is read on the matching dispatch thread (which must be allocation-free), a copy-on-write read path that allocates on write is acceptable — but this must be stated. Leaving this open risks an undocumented allocation on the matching dispatch thread or an undocumented data race.

5. **[Hot path / `encodeBody` buffer ownership] The caller-supplied buffer ownership contract is not defined.** `encodeBody(event, buf)` writes into a "caller-supplied buffer." The SBE feed (F-037 Rule PLG-5) uses a pre-allocated buffer from `BookChangedBufferPool` and the ownership protocol is fully documented (architecture §4.4). F-038 does not describe who allocates the body buffer, how many such buffers exist, whether they are per-plugin, per-instrument, or per-event-type, what happens if a plugin writes more bytes than the buffer can hold, and when ownership returns to the dispatcher. Without this the allocation-free guarantee in FMP-5 is unverifiable. The design should document the body-buffer lifecycle to the same level of detail as architecture §4.4's `InProcessTransport` buffer ownership protocol.

6. **[Hot path / zero-length-body side-effects on downstream coalesce] The `SafePluginProxy` returns a zero-length body on exception (design §8.4), but the downstream effect on F-026's pending-slot coalesce is not documented.** F-026's coalesce machinery holds a `DELTA` or `SNAPSHOT` slot per session per instrument. If the proxy returns zero bytes, the dispatcher presumably skips scheduling `frameForSession` for that plugin's sessions. The result for those sessions is a missed event — a `RptSeq` gap. The design correctly notes this (§9) and says the subscriber re-subscribes on gap detection. However, the design does not say whether the coalesce slot is cleared, upgraded, or left untouched when the dispatcher drops an event for a degraded plugin. If the slot is left in `DELTA` state, the next successful encode for that instrument will coalesce into the stale slot and produce a `SNAPSHOT` upgrade — correct behaviour, but the design should state it explicitly rather than leaving it to implementation inference.

7. **[Data flow / `parseDialectMdReqExtensions` thread context mismatch]** Design §4.6 says the hook "MUST be allocation-free at the matching-thread granularity but MAY allocate when accessed on session-owned threads." The component map (§5, flow 8.3) shows `parseDialectMdReqExtensions` being called from `MarketDataAcceptor` on a QFJ session thread — not the matching dispatch thread — which is consistent with "MAY allocate." However, design §4.4 (dispatcher fan-out) says the dispatcher calls `encodeBody` on the matching dispatch thread and also calls `plugin.encodeSnapshotFullRefreshBody` to drive the subscribe-time snapshot (flow 8.3 step `DISP->>POVER`). The snapshot encode triggered by a subscribe is initiated from the QFJ session thread (`SA->>DISP: requestImmediateSnapshot`), but the actual encode invocation in flow 8.3 shows it occurring in `DISP`, implying the dispatcher thread. It is not clear whether the subscribe-triggered snapshot encode runs on the session thread (acceptable allocation profile) or the matching dispatch thread (must be allocation-free). This needs to be stated explicitly.

8. **[HA / plugin subscription state not replicated — F-014 gap needs explicit scope statement]** Requirements §Out-of-Scope flags "HA replication of plugin-local subscription state" under F-014. The system design (architecture §3.11, §3.12) documents that on market-data process failover, `SubscriptionRegistry` is rebuilt organically as subscribers reconnect and resubscribe. F-038 extends the registry with plugin-local extension state (SUB-2). After failover the new primary has no extension state — every subscriber must re-subscribe with the full dialect-specific `MDReqGrp` extension tags to rebuild it. This is correct behaviour for v1, but the design should explicitly state it (a sentence in §9 error handling / "venue restart while subscriptions are active" is the natural location) and should cross-reference the F-014 downstream-impact flag in the requirements' "Out of Scope" list. Currently the design's recovery description is implicit.

9. **[HA / multi-process topology with market-data process failover and session-bound plugin registry] In Topology B/C, when the market-data primary fails and the standby promotes, the standby has no `MdFixPluginRegistry` loaded.** Architecture §3.11 documents that the market-data standby tails the `BookChanged` stream and builds `DepthCache` while the primary holds the acceptor port. On promotion, the standby opens the acceptor and serves subscribers. F-038 introduces `MdFixPluginRegistry`, `DictionaryMerger`, and `SessionDialectResolver` as boot-time-only components. The design must state that the standby process must also load and initialise the full plugin registry at startup (not only when it acquires the lease), so that when it promotes it can immediately resolve dialects, validate dictionaries, and dispatch events. The current design says nothing about how the standby's plugin registry is populated or when it is ready.

10. **[Configuration schema] The F-038 config keys are not integrated into architecture §5.** The requirements document defines nine `market.md-fix.*` configuration keys. None of these appear in architecture §5 (the configuration schema section), which is the authoritative reference for the config key catalogue. The tech-design phase must add an `md-fix` subsection to §5 (or confirm they belong to an extension schema document) so that the config schema remains the single source of truth. The `market.md-fix.sessions.<senderCompId>.format-id` key also needs to be integrated with the existing `market.market-data.*` session config and with the session config table in §5.6.

11. **[ADRs not yet filed] Three ADRs are listed as deliverables in the problem statement (D1, D5, D6) but are not present in `docs/system-design/system/decisions/`.** The decisions directory currently ends at ADR-028. The architectural choices that these ADRs would document (plugin scope = translation-only; two parallel SPIs; strangler-fig migration) are decided and rationale is present in design §3, but they are not yet filed as ADRs. This violates the project convention that each material architectural decision appears in the decisions directory and is cross-referenced from the feature design. The three ADRs must be filed before implementation begins.

12. **[Data flow / subscribe-time snapshot encode and `RptSeq` consistency] Flow 8.3 shows the dispatcher calling `encodeSnapshotFullRefreshBody(snapshotEvent, buf)` at subscribe time. The source of `snapshotEvent` is not stated.** The `DepthCacheSnapshotProvider` (T-0104) is described as the authoritative source for both `RptSeq` and book state. The design (§5.2 "Reused/extended") confirms each FIX session thread holds its own `DepthCacheSnapshotProvider` instance per T-0104's flyweight-not-shared contract. But flow 8.3 shows the dispatcher calling `encodeSnapshotFullRefreshBody` — not the session thread. If this call happens on the matching dispatch thread, which `DepthCacheSnapshotProvider` instance is used? If the dispatcher holds a shared instance, that violates T-0104's flyweight-not-shared contract. If the dispatcher holds per-session instances, the allocation and lifecycle of those instances must be documented. The design should state explicitly how the subscribe-time snapshot is sourced when `encodeSnapshotFullRefreshBody` is dispatched from outside a session-owned thread.

---

## Layer Isolation Assessment

**F-038 components (new):** The design positions `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, and `DictionaryMerger` as new components but does not assign them to a module. By analogy with F-037 (`MdSbeEventDispatcher` in `market-marketdata`), these logically belong in `market-marketdata`. `SessionDialectResolver` extends F-005's session config and logically belongs in `market-session`. No cross-layer dependency violations are implied by the design, but no module graph update is documented — this is the subject of Condition 1.

**F-026 strangler-fig cut (body-encoder only):** The cut point is clearly at the `MdMessageEncoder` family inside `market-marketdata`. The design explicitly leaves F-026's framing, coalesce, writer pool, and entitlement model untouched, all of which live in `market-marketdata`. No session-layer or matching-layer boundary violations are introduced.

**`SubscriptionRegistry` promotion to platform-shared:** SUB-1 promotes the registry from an F-026 internal to a platform-shared component. This is within `market-marketdata` (same module as F-026's existing registry). No new cross-layer dependency is introduced.

**Plugin SPI surface (FMP-4):** Plugins are explicitly prohibited from owning ports, acceptors, or session state. This correctly keeps session machinery in `market-session` / F-005 and prevents a plugin from importing `market-session` internals. The isolation law is satisfied by design.

**Parallel SPI decision (two SPIs):** The decision to keep F-037's `MdSbeFormatPlugin` and F-038's FIX-MD SPI as two independent SPIs is correct. A unified SPI would require `market-marketdata` to carry FIX-session-specific framing logic, coupling it to `market-session`. The isolation is maintained.

**Overall:** Layer isolation is satisfied conceptually. The gap is documentation of module assignments (Condition 1).

---

## Threading Model Assessment

| Thread | Owner | Input | Output | Shutdown hook | F-038 status |
|--------|-------|-------|--------|---------------|--------------|
| Matching dispatch thread (per-instrument) | `market-matching` | Sequencer log / MPSC | SPSC, off-path queues | Documented §3.14 | F-038 adds `encodeBody` call per plugin per event; cost documented as < 5 µs. Hot-path allocation-free constraint applies (FMP-5). Thread identity confirmed. |
| Market Data Consumer thread | `market-marketdata` | Per-instrument off-path queue | `DepthCache`, `SnapshotPublisher` | Documented §3.14 step 7 | This thread is the most likely home for the `MdFixEventDispatcher` drain loop. Not confirmed in the design — Condition 2. |
| FIX MD writer pool threads | `market-marketdata` | Pending slot / coalesce queue | FIX session sockets | Not fully documented in §3.14 for F-038 | F-038 adds `frameForSession` work on these threads. Drain order not updated — Condition 3. |
| QFJ session threads (market-data port) | `market-session` | FIX acceptor socket | Subscription registry, snapshot dispatch | Documented §3.14 | F-038 adds `parseDialectMdReqExtensions` call here; `SessionDialectResolver` consulted at Logon. Thread context is correct for these hooks. Condition 7 (subscribe-time snapshot thread affinity) needs resolution. |

**`SafePluginProxy` sliding-window counter:** The proxy maintains a per-plugin sliding-window failure counter. The counter is written on exception (which occurs on the calling thread — matching dispatch thread for `encodeBody`, writer thread for `frameForSession`). If the proxy is called from both thread types, the counter must be thread-safe. The design does not state whether a single counter is shared across both call sites or whether there are separate per-call-site counters. This is a minor gap; the recommendation is to use an atomic counter accessible from both threads.

---

## Data Flow Coverage

**Documented and complete:**
- Outbound `BookChanged` → two sessions on different dialects (§8.1): well-formed, illustrates two-stage fan-out.
- Inbound `35=V` with no dialect mapping → Logon reject (§8.2): complete.
- Inbound `35=V` on overlay session with extended MDReqGrp (§8.3): mostly complete, but subscribe-time snapshot thread affinity is unresolved (Condition 7 / Condition 12).
- Plugin throws during body encode → `SafePluginProxy` intercepts (§8.4): complete. Zero-length-body downstream effect on coalesce slot not stated (Condition 6).
- Boot sequence (§8.5): complete.

**Missing or underdefined flows:**
- **Session disconnect / unsubscribe:** no flow shows a session unsubscribing or disconnecting with active subscriptions. The shared `SubscriptionRegistry` must be cleaned up on session teardown (QFJ `onLogout`). This is standard behaviour for F-026, but F-038 adds plugin-local extension state (SUB-2) that must also be cleaned up. The design should include an unsubscribe flow or state that cleanup is entirely platform-side (no plugin hook needed for cleanup).
- **Overlay session `encodeBody` delegation:** the design says the overlay plugin is wrapped in its own `SafePluginProxy` and dispatched independently. It does not show how the overlay's `encodeBody` method calls the base's encoder or whether the overlay calls the base directly (tight coupling) or re-encodes independently. §6.4 says "the plugin's encoder ... walks the effective dictionary at boot to derive its encode loop" or is "hand-rolled." For overlays that add a tag to a base-encoded body, there must be either a call from overlay to base, or a shared encoder API — neither is described. This needs to be addressed in the design.
- **F-026 migration rollback flow:** §7.4 documents the rollback path but only at a high level. The specific sequence of config changes needed to revert a partially-migrated deployment (some sessions already on explicit formatId mappings, others still on the compat-default) is not documented.

---

## NFR and Success Criteria Gaps

F-038 does not introduce new NFRs or success criteria; it extends an existing feature. Relevant NFRs evaluated in scope:

**N-03 / FMP-5 (allocation-free matching dispatch):** the two-stage dispatcher satisfies the structural requirement — body encoding is on the matching dispatch thread, framing on writer threads. However, the body-buffer ownership contract is unspecified (Condition 5), leaving the allocation guarantee unverifiable.

**N-04 (off-path work does not block matching):** `SafePluginProxy` provides the runtime isolation (try/catch + return zero-length body). The matching thread is never blocked by a plugin failure. This is satisfied.

**N-08 (extensible, new format requires only a new plugin):** the SPI is designed to satisfy this NFR. Verified: no changes to `market-matching`, `market-session`, or `market-sequencer` are required to add a new FIX dialect.

**MIG-2 (byte-identical parity):** the parity verification mechanism (wire-diff IT, §7.3) is well-defined. The list of non-deterministic fields (MsgSeqNum, BodyLength, CheckSum, SendingTime, SenderCompID, TargetCompID) is complete.

---

## Configuration Schema Gaps

The following F-038 configuration keys are defined in requirements §Configuration but absent from architecture §5:

| Key | Missing from |
|-----|-------------|
| `market.md-fix.enabled` | §5.3 (market data section) |
| `market.md-fix.plugins.<formatId>.enabled` | §5.3 |
| `market.md-fix.sessions.<senderCompId>.format-id` | §5.6 (sessions table) or new §5.x |
| `market.md-fix.migration.f026-compat-default` | §5.3 |
| `market.md-fix.plugin-degraded.consecutive-failures` | §5.9 |
| `market.md-fix.plugin-degraded.window-seconds` | §5.9 |
| `market.md-fix.dictionary.validation-strictness` | §5.3 |
| `market.md-fix.dictionary.load-timeout-seconds` | §5.3 |
| `market.md-fix.plugins.<formatId>.config.*` | §5.3 |

The `market.md-fix.sessions.<senderCompId>.format-id` key deserves particular attention: it must be integrated with the F-005 per-session config table (§5.6) or clearly separated from it. The current §5.6 session config table has no `format-id` slot. Since DIA-1 extends F-005's session config, a new column or sub-block in §5.6 is the natural place.

---

## High Availability Assessment

**Market-data process failover:** F-038 must verify that the standby market-data process initialises its `MdFixPluginRegistry`, `DictionaryMerger`, and `SessionDialectResolver` at startup, not only when it acquires the lease. This is the standard pattern for all other warm-standby components (architecture §3.11 Phase 0). The design is silent on this — Condition 9.

**Session subscription state on failover:** SUB-3 correctly specifies that subscriptions are not persisted across restart. After failover, all subscribers reconnect and re-subscribe. Plugin-local extension state (SUB-2) is rebuilt via re-subscription. This is consistent with the existing F-026 and F-013 HA model. Flagging for F-014 (SUB out-of-scope note) is appropriate. Condition 8 asks for an explicit statement in the design.

**Plugin lifecycle on failover:** plugins are boot-time-only (v1). On failover, the promoted standby was started with the same plugin jars (operational constraint). The design correctly prohibits hot-reload. No HA gap in plugin lifecycle itself.

**Single point of failure — `DictionaryMerger` output:** the merged effective dictionary is described as "cached for the venue process lifetime." If the standby has loaded the same plugin jars, it will produce an identical merged dictionary independently, which is correct. If plugin jars are updated between primary failure and standby promotion (a deployment race), the standby may have a different effective dictionary than the primary had. This is an operational risk, not a design flaw, but the tech-design phase should document that all active processes in a venue must load identical plugin jars.

---

## Low Latency Assessment

**Allocation-free guarantee on the matching dispatch thread:** the two-stage encode design (body once on matching dispatch thread, frame per session on writer threads) is structurally sound and mirrors the proven F-026 serialize-once invariant. Body-buffer lifecycle is the unresolved gap (Condition 5).

**`encodeBody` < 5 µs target:** the performance target (§10) is stated and reasonable. The design correctly notes that at realistic subscriber counts (tens) the O(N plugins) cost on the matching dispatch thread is small. The dominant cost reduction (O(N subscribers) → O(N plugins)) is the correct analysis.

**`SubscriptionRegistry` iteration on matching dispatch thread:** the dispatcher iterates the registry to find sessions per instrument per plugin. At tens of subscribers and single-digit plugins this is a bounded linear scan, but it is not stated whether the registry iteration is lock-free, copy-on-write, or segment-locked. Given that session threads write to the registry on subscribe/unsubscribe, an unsynchronised read from the matching dispatch thread is a data race. A concurrent read without allocation (e.g., a pre-built read-only snapshot or a lock-free iteration over a stable array) must be explicitly chosen and documented (Condition 4).

**`SafePluginProxy` sliding-window counter:** the counter is incremented on exception, which is off the hot path. No allocation concerns arise here since exceptions are exceptional.

**JIT monomorphic dispatch:** the design adds new virtual dispatch points on the matching dispatch thread (`plugin.encodeBody` via `SafePluginProxy`). At realistic plugin counts (2–4 in-tree plugins), the JVM will observe megamorphic dispatch at the proxy's SPI call sites. The architecture's monomorphic-dispatch invariant (§4.3) was written for `MatchingEngine.submit()` and `Transport.offer()`, not for the plugin SPI. At low plugin counts megamorphic dispatch at `encodeBody` adds at most tens of nanoseconds per call — negligible against the 5 µs body-encode target — but this should be acknowledged in the design rather than left as an implicit gap.

---

## Design-Level Recommendations

1. **Assign each new F-038 component to a Maven module in design §5 and update `build-and-test.md`.** Expected assignment: `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, `DictionaryMerger` → `market-marketdata`; `SessionDialectResolver` → `market-session`.

2. **Document the body-buffer ownership protocol** (owner allocation source, capacity, return to pool after dispatcher drop-or-schedule, overflow behaviour) in design §4.4 with the same rigour as architecture §4.4.

3. **Update architecture §4 threading model** to include: the `MdFixEventDispatcher` drain loop (which thread it runs on, confirmed to be the Market Data Consumer or a separate thread); the writer pool's updated description noting `frameForSession` callbacks; shutdown drain ordering for F-038's dispatcher.

4. **Specify the `SubscriptionRegistry` concurrency contract**: whether reads from the matching dispatch thread use copy-on-write, a concurrent data structure, or a reader-writer lock, and whether the read path is allocation-free.

5. **File the three ADRs** (plugin scope = translation-only; two parallel SPIs; strangler-fig migration) to the `docs/system-design/system/decisions/` directory. These decisions are made and the rationale is present in design §3; the ADRs are the required canonical record.

6. **Resolve the subscribe-time snapshot thread affinity** (Condition 7 / 12): explicitly state whether `requestImmediateSnapshot` dispatches the `encodeSnapshotFullRefreshBody` call on the session thread or the matching dispatch thread, and document which `DepthCacheSnapshotProvider` instance is used in each case.

7. **Add an unsubscribe / session-disconnect data flow** to §8 showing cleanup of plugin-local extension state from the shared `SubscriptionRegistry`.

8. **Document the overlay `encodeBody` delegation model**: whether the overlay's `encodeBody` calls the base's encoder directly, delegates to a shared encoder, or re-encodes the entire body independently. This has correctness implications for the "base-first-then-overlay" requirement (EXT-3) and for the parity test (AC-4 / AC-5).

9. **Add the `market.md-fix.*` config keys to architecture §5**, integrating `format-id` into the §5.6 session config table and the operational keys into §5.3 and §5.9.

10. **Add a sentence in design §9 (error handling, "venue restart while subscriptions are active" row)** stating that plugin-local extension state (SUB-2) is lost on restart and must be rebuilt via re-subscription, and cross-reference the F-014 downstream-impact flag.

11. **Standby process plugin registry initialisation**: add a note in design §2 (scope) or §4.2 lifecycle stating that in Topology B/C deployments, the standby market-data process must load and initialise the full `MdFixPluginRegistry` at process startup, not only at lease acquisition. The effective dictionaries must be ready before the standby accepts the FIX acceptor port on promotion.
