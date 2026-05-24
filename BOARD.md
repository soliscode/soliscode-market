# BOARD

Next task ID: T-0134
Last reconciled: 2026-05-24 — thirty-sixth pass: **T-0128 decomposed into 2 sub-tasks (T-0132 ArtioFixTranslator + T-0133 outbound builders / SecurityStatus); T-0128 demoted Planned → Blocked as a sub-umbrella.** At T-0128 execution start, the filed scope was measured at ~2,646 LoC production + ~3,140 LoC test mirror across 6 classes — too large for one session at the original ~2–3-session estimate. Per CLAUDE.md §"No unilateral decomposition", the user authorised the split (2-task option). The chain is now: **T-0132 (Planned)** ships `ArtioFixTranslator` alone (1,618-LoC class + 7 mirror test files); **T-0133 (Blocked on T-0132)** ships the five outbound / SecurityStatus siblings (`ArtioExecutionReportBuilder`, `ArtioTradeCaptureReportBuilder`, `ArtioKillSwitchNotifier`, `ArtioSecurityStatusBroadcaster`, `ArtioSecurityStatusRequestHandler`) + their 5 mirror test files. T-0128's umbrella body preserves the original 6-AC contract and routes each box to T-0132 or T-0133. T-0123 grand-umbrella's `blocked-by` stays `[T-0128, T-0129, T-0130, T-0131]` unchanged (T-0128 closes mechanically when both sub-tasks close, and that closure unblocks T-0129). Estimate refresh: data-layer total ~4–6 sessions (up from T-0128's filed ~2–3) — kept as a sub-umbrella to make the increase visible against ADR-024's 21–28-session bound. No code changes in this pass — task-ledger restructure only, on branch `T-0128-artio-data-layer-siblings` (kept under that name for the split commit; T-0132's branch starts fresh off the new master tip). Next task ID bumped to T-0134.
Previous reconcile: 2026-05-22 — thirty-fifth pass: **T-0127 closed → BOARD-DONE.md; T-0128 promoted Blocked → Planned.** First T-0123 sub-task shipped end-to-end on branch `T-0127-artio-testkit-spike`: two design notes published under `docs/tech-design/artio-migration/` — (a) [`test-support-coexistence.md`](docs/tech-design/artio-migration/test-support-coexistence.md) maps Artio TestKit `FixLibrary.initiate(...)` + `Reply<Session>` + `SessionHandler.onMessage` onto the full `FixTestClient` public-API surface (~30 methods); chooses **Option B `FixView` tag-based adapter** for the captured-message element type as the lowest-blast-radius path to the T-0131 zero-`quickfix.*` closure gate; (b) [`session-coexistence-shim.md`](docs/tech-design/artio-migration/session-coexistence-shim.md) records the design choice that the shim is **not a runtime feature-flag** — T-0128 lands Artio classes as package-private new-class siblings (`ArtioFixTranslator` alongside `FIXTranslator`, etc.) with unit tests but no production bean wiring; T-0129 then performs the big-bang per-layer switch in `market-app/SessionConfiguration.java`. `SessionRegistry` cross-engine state question resolved via string-projection (`"FIX.4.4:SENDER->TARGET"`) — same approach the F-037 SBE control plane already uses (T-0122). `ForceLogoutIoFilter` replacement charted (Artio `AuthenticationStrategy` already used by T-0121's MD engine). **Stop-and-report decision**: test-support migration cost estimated at ~5.5 sessions (FixView skeleton 0.5 + FixTestClient rewrite 1.5 + 84-system-test sweep 2.5 + regression chase 1.0) — fits inside T-0129's ~6–8 session envelope; **no separate task filed**. Optional PoC skipped with rationale — T-0121 already exercises `FixLibrary` end-to-end and Artio's own `artio-system-tests` jar (already on test classpath) covers the symmetric initiator API. Index extended to show the T-0123 sub-task chain in the estimated-effort table. Full reactor `mvn install -DskipTests -Djacoco.check.skip=true` BUILD SUCCESS in 1:52 min across all 18 modules; full reactor `mvn test` BUILD SUCCESS in 3:48 min — Checkstyle + ErrorProne + NullAway green. All 5 acceptance boxes ticked. T-0128 (translator + builders + SecurityStatus sibling-class migration) promoted Blocked → Planned (only blocker T-0127 now in BOARD-DONE). T-0123 umbrella's `blocked-by` shrunk to `[T-0128, T-0129, T-0130, T-0131]`. No new tasks filed. Next task ID stays T-0132.
Previous reconcile: 2026-05-22 — thirty-fourth pass: **T-0123 decomposed into 5 sub-tasks (T-0127 through T-0131); T-0123 demoted Planned → Blocked as the umbrella.** Per CLAUDE.md §"No unilateral decomposition", T-0123's filed ~12–16-session scope was flagged at session start as too large for one session and the user authorised the split (5-task coarser variant; umbrella retained). New sub-tasks under the umbrella, in execution order:

- **T-0127** (Planned) — FixTestClient TestKit spike + QFJ↔Artio coexistence-shim design. The risk-assessment session T-0123's body explicitly calls for ("assess in the first session and stop-and-report if test-support looks like >6 sessions on its own"). Output is a short design note + optional PoC; no production wiring changes.
- **T-0128** (Blocked on T-0127) — Pure-data layer: `FIXTranslator` decoders, outbound builders (`ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `KillSwitchNotifier`), and the SecurityStatus pair (`SecurityStatusBroadcaster` + `SecurityStatusRequestHandler`). Side-by-side with QFJ via the coexistence shim from T-0127.
- **T-0129** (Blocked on T-0128) — Big-bang per-layer acceptor switch per ADR-024 §"Why big-bang, not gradual": all three acceptors (OE / Admin / DropCopy) + RFQ session wiring + `SessionRegistry` lifecycle + `FixTestClient` rewire + ~660 tag-access sites + 84 system-test rewires. Largest single sub-task (~6–8 sessions estimated); the coexistence shim retires at the end.
- **T-0130** (Blocked on T-0129) — HA-topology smoke test: warm-standby Artio engine + sub-second RTO under primary kill, the load-bearing AC-7 from the original T-0123.
- **T-0131** (Blocked on T-0129, T-0130) — Final acceptance gate: `BrokerPathLatencyIT` p99 hold vs T-0037 baseline, `HotPathAllocationProfilingIT` no regression, zero `quickfix.*` across the 5 session-layer modules, full reactor green. Closure of T-0131 mechanically closes the T-0123 umbrella.

T-0124's `blocked-by: [T-0123]` is preserved unchanged — when the umbrella closes, T-0124 (QFJ-dependency removal + ADR-024 sunset) unblocks. No code changes in this pass — purely task-ledger restructure on branch `T-0123-session-artio-migration-split`. Next task ID bumped to T-0132.
Previous reconcile: 2026-05-22 — thirty-third pass: **T-0122 closed → BOARD-DONE.md; T-0123 promoted Blocked → Planned.** Phase 1 cleanup shipped end-to-end on branch `T-0122-retire-qfj-md-code`. F-037 SBE control plane port: new `MdSbeArtioFixControlPlaneAcceptor` (Artio `SessionHandler` + reusable `OtfParser` body decoder + hand-framed `35=Y` reply via `MdArtioFixFramer.frame(..., spliceOffset=4)` so the framer prepends 34/49/52/56 and splices 262 between the msg-type prefix and the body). Old QFJ `MdSbeFixControlPlaneAcceptor` (484 LoC implementing `quickfix.Application` + `ThreadedSocketAcceptor`) deleted. Wiring in `MdSbeConfiguration`: dedicated control-plane `FixEngine` bound to `market.md-sbe.control-plane.fix.port` (default 9580) with distinct Aeron inbound/outbound stream IDs (11/12 — the F-038 MD engine uses defaults 1/2) and a per-context-unique `monitoringFile` so two engines can co-reside in one JVM under the same Aeron MediaDriver; per-engine `FixLibrary` + `SessionAcquireHandler` (yields the singleton acceptor bean) + `ControlPlaneLibraryPoller` lifecycle-managed by Spring. `MdSbeFixControlPlaneAcceptorTest` rewritten as `MdSbeArtioFixControlPlaneAcceptorTest` — same 4 ACs (subscribe-accept tags 10000-10004, unauthorised reject, unknown-symbol reject, unsubscribe ack) + 2 new (missing-symbol reject, unsupported subscription-request-type reject) — 6/6 green via Mockito `Session`/`CompositeKey` mocks and a `CapturingAcceptor` `send()` override that snapshots the assembled body via the new `bodyBufferRange(int)` protected test hook. Session-key compatibility preserved: the Artio acceptor synthesises `"FIX.4.4:VENUE->FIRMA"` strings from `Session.compositeKey()` so `MembershipServiceEntitlements.parseSessionId` keeps working unchanged. QFJ removed from `market-marketdata/pom.xml` compile deps; `quickfixj-messages-fix44` kept in test scope only (the `FixMdRegistryBootFailureTest` loads `FIX44.xml` as a classpath resource for dictionary-merge boot validation). `docs/tech-design/reference/dependency-management.md` updated to note QFJ is now session-layer-only. Full reactor `mvn install` + `mvn test` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green; perf-IT triad (`MarketDataLatencyIT` A + `MarketDataLatencyTopologyBRelayIT` + `MarketDataLatencyTopologyCIT`) green (T-0126's anchor numbers hold — T-0122 doesn't touch the hot data path). All 3 acceptance boxes ticked. **T-0123 (session-layer Artio migration)** promoted Blocked → Planned (only blocker T-0122 is now in BOARD-DONE; T-0121 was already in BOARD-DONE). T-0124 stays Blocked on T-0123. Next task ID stays T-0127.
Previous reconcile: 2026-05-22 — thirty-second pass: **T-0126 closed → BOARD-DONE.md (path 1 — PROCEED Phase 2, QFJ abandoned); T-0115 cancelled → BOARD-DONE.md; T-0122 promoted Blocked → Planned.** T-0126's strategic re-decision filed with user sign-off after capturing post-tuning Artio relay-shape numbers (Topology B-Relay snapshot-rtt p99 = 3.767 ms; Topology C 3.906 ms — both meet the venue's `p99 < 5 ms` target on the production-shape topologies). QFJ relay-shape measurement was consciously descoped during sub-scope C — not on time grounds, but because production targets relay-shape, ADR-024's HA-topology re-open trigger has no QFJ-only solution, and QFJ's Topology A advantage doesn't translate. **Path 1 (PROCEED Phase 2)** filed in `docs/system-design/system/decisions/024-fix-engine-defer-artio-migration.md` "Update — 2026-05-22" and `docs/tech-design/artio-migration/perf-report.md` sub-scope C section. T-0126's branch shipped 5 new perf ITs (`MarketDataLatencyTopology{BRelay,C}IT`, `MarketDataThroughputTopology{B,BRelay,C}IT`), fixed two pre-existing T-0121 Wave 4b regressions in-flight (`matchingEventBroker` bean conflict in `206de5c`, missing Artio MD configs in `MarketDataRelayApplication.@Import` in `9dff63a` — both relay-shape system tests on master were broken by T-0121 and now pass), applied four user-supplied Artio tuning tips (the byte[]/int/int encoder swap + `MessageValidationStrategy.none()` + `-Dagrona.disable.bounds.checks=true` dropped Topology C snapshot-rtt p99 from 22.173 ms to 3.906 ms — 82% improvement, the single biggest win of the closing session), and codified the "all three topologies" perf-test policy in `docs/tech-design/reference/build-and-test.md §9` so the next perf-driven decision can't miss the Topology A vs production gap. **T-0115 (QFJ writer-thread shave) cancelled** — premise moot now that QFJ is being retired; the Artio path's tuning surface supersedes. **T-0122 (Phase 1 cleanup, retire dead QFJ MD code)** promoted Blocked → Planned (its only blocker T-0121 is in BOARD-DONE; T-0126 closure unlocks). T-0123 stays Blocked on T-0122; T-0124 stays Blocked on T-0123. T-0126 branch is `T-0126-md-perf-topology-bc` (10+ commits, full reactor green with Checkstyle + ErrorProne + NullAway). Merge to master with closure. Next task ID stays T-0127.
Previous reconcile: 2026-05-22 — thirty-first pass: **T-0125 closed → BOARD-DONE.md; T-0126 filed under `## Planned`.** T-0125's Topology A measurement on the Artio MD path landed cleanly (sustained ceiling ~16 k events/sec, loss% ≤ 5% in the operating zone, allocation gates green) but exposed a load-bearing limitation: Topology A is not production. Production = Topology B (Chronicle Queue relay) or Topology C (Aeron relay), each interposing a relay process between matching and the MD acceptor. That relay-channel IPC hop is paid by *both* engines on B/C — meaning the Topology A latency comparison (QFJ 3 ms p99 vs Artio 8 ms p99) is apples-to-oranges relative to production. Sub-scope B's strategic re-decision (proceed/pause/rollback Phase 2) was deferred for that reason. T-0126 picks it up with explicit Topology B + C latency + throughput measurement for both engines (Artio on master + QFJ on a sibling branch off `122def2^` with the FIX 4.4 spec-compliance fixes — `MDUpdateAction (279)`, `writePriceField (270)` — cherry-picked). Sub-scope α (QFJ Topology A baseline) was attempted on a sibling branch but hit a `cli-rx=0` parser-drop puzzle attributable to the missing 279 fix on that commit; re-attempt happens in T-0126 against the cherry-picked branch where the comparison is clean. **Going-forward policy** raised by the user during close: future MD perf work measures latency *and* throughput on **all three topologies** (A + B + C), not just A; T-0126 establishes the harness for that and documents the rule in build-and-test.md. T-0122 / T-0123 / T-0124 stay in `## Blocked` pending T-0126's outcome. T-0121 stays live on master as the forward bet during the comparison window. Production-default tuning landed during T-0121 close (DEDICATED Aeron threading, busy-spin library poll, writer-unpark-on-offer) carries forward unchanged. No tasks promoted from `## Blocked`. Next task ID bumped to T-0127.
Previous reconcile: 2026-05-22 — thirtieth pass: **T-0121 closed → BOARD-DONE.md; T-0125 filed under `## Planned`.** Phase 1 Artio MD migration shipped on branch `T-0121-marketdata-artio-migration` (~20 commits ahead of master at close). The migration code is in (zero `quickfix.*` in `market-marketdata/src/main`; 319/319 unit tests; Topology-A MD system tests pass end-to-end; perf-IT triad green within their in-source dev SLOs). The original task perf bar (`MarketDataLatencyIT.md.snapshot-rtt` p99 ≤ 1.0 ms) was **NOT met** — measured tuned p99 ≈ 8 ms vs pre-Artio QFJ post-T-0113 p99 = 3.195 ms. Stop-and-report condition triggered and reported. Closing-session investigation isolated three latency sources (1 ms default library-poll-idle parking; SHARED Aeron media-driver threading; writer thread polling without unpark) and recovered ~5 ms of the regression via tuning; the remaining ~5 ms p99 gap vs the QFJ baseline is architectural (Aeron IPC's per-message framing overhead exceeds QFJ's direct socket write for single-message-per-RTT workloads). **The empirical finding invalidates ADR-024's premise that QFJ was the latency bottleneck on this path.** T-0125 filed to capture (a) the production-required throughput measurement that latency alone doesn't show (Aeron's intended strength) and (b) the strategic re-decision for Phase 2 (T-0123 session migration) — Phase 2 proceeds, pauses, or T-0121 rolls back. T-0122 / T-0123 / T-0124 stay in `## Blocked` pending the T-0125 outcome. Closing session also fixed three pre-existing bugs surfaced by the end-to-end perf verification: `Fix44StandardPlugin` was emitting raw fixed-point integers for `MDEntryPx (270)` instead of FIX 4.4 standard decimal; the incremental refresh body was missing the FIX 4.4 required `MDUpdateAction (279)` first field of each `NoMDEntries` group; the Aeron MediaDriver shared the user-scoped temp directory, causing CnC collisions when two `@SpringBootTest` contexts spin up in the same JVM (now per-context UUID-suffixed). Tuning landed as production defaults in application.yml + `ArtioProperties` (`media-driver-threading-mode: DEDICATED`, `library-poll-idle-ms: 0` busy-spin). No tasks promoted from `## Blocked`. Next task ID bumped to T-0126.
Previous reconcile: 2026-05-21 — twenty-ninth pass: **T-0120 closed → BOARD-DONE.md; T-0121 promoted Blocked → Planned.** First implementation task of the QFJ → Artio migration shipped end-to-end on branch `T-0120-artio-aeron-infrastructure` (four commits, merged to master) per the per-task git-branching rule in CLAUDE.md. (a) Maven dependencies: pinned `artio.version=0.168` (matches our Aeron 1.47.5 line; Artio 0.168 targets Aeron 1.47.4 upstream and is binary-compatible at the minor-version boundary); added `artio-core` + `artio-codecs` to compile scope in `market-app` plus `aeron-driver` (embedded Media Driver needs the driver jar, not just the client); `artio-system-tests` to test scope; `dependency-management.md` reference doc updated. (b) `ArtioProperties` — `@ConfigurationProperties` record bound to `market.artio.*` with nested `Engine` record. (c) `ArtioInfrastructureConfiguration` — Spring `@Configuration` gated by `market.artio.enabled=true`; provides embedded `MediaDriver` bean (lifecycle-managed; conditional on `external-driver=false`) and `FixEngine` bean (lifecycle-managed; ties to driver's `aeronDirectory`; in-memory persistence per ADR 032 Q2 — `logInbound`/`logOutbound` off to suppress Aeron Archive initialisation). (d) `application.yml` — `market.artio.*` defaults; `enabled: false` so adding the jars doesn't change boot behaviour until T-0121 flips the default. (e) `ArtioInfrastructureSmokeTest` — plain `@Test` boots `MediaDriver` + `FixEngine` bound to an ephemeral port, sends a hand-crafted FIX 4.4 Logon over raw TCP, asserts the engine responds with `35=A`. 3.2 seconds end-to-end. Full reactor `mvn install` + `mvn test` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green; no QFJ regression. All 5 acceptance boxes ticked. **Open question flagged for T-0121's first session**: ADR 032 Q1 "single engine, four FIX session configs" needs validation against Artio's `bindTo()` semantics — three possible resolutions captured in the T-0121 task body. No tasks promoted from `## Blocked` other than T-0121 itself. T-0122 / T-0123 / T-0124 chain still intact. Next task ID stays T-0125.
Previous reconcile: 2026-05-21 — twenty-eighth pass: **T-0119 closed → BOARD-DONE.md; T-0120 promoted Blocked → Planned.** Design-only task shipped end-to-end in a single session: (a) ADR-024 amended from "deferred" to "superseded by ADR 032" with refreshed surface inventory (187→215 files, 40-45k→53k LoC, 84→115 system tests, 660→293 tag-access sites recounted under stricter methodology). (b) **ADR 032 — Artio migration** (`docs/system-design/system/decisions/032-artio-migration.md`) — phased two-phase plan; four open questions resolved with rationale: single Artio engine with four FIX session configs (Q1), in-memory `MessageStore` for T-0121 with Aeron Archive deferred to T-0123 (Q2), relay-channel-driven standby for T-0121 with Library/Engine virtual-IP handoff for T-0123 (Q3), field-level parity not byte parity with `Fix44StandardPluginWireParityTest` retiring (Q4). F-038 plugin-contract preservation appendix folded in — external plugin authors do not need their own Artio codegen pipeline; outbound bytes pass through unchanged; inbound custom tags use Artio's `OtfFix` decoder via the existing `parseDialectMdReqExtensions` SPI; `frameForSession` + `PreEncodedRaw*Message` family retire as net deletions. (c) **System-design doc** (`docs/system-design/system/artio-migration.md`) — operational topology, dictionary codegen pipeline, dual-engine window strategy, observability. (d) **Tech-design folder** (`docs/tech-design/artio-migration/`) — eight files including per-task file-level commit lists, test plan with stop-and-report triggers, external-plugin migration note, and metric/log/dashboard transition plan. **ADR numbering note**: started as ADR 031 (next free slot); discovered mid-task that 031-fix-md-strangler-fig.md already existed; renumbered to ADR 032 before publication; all cross-references updated. T-0120 (Artio + Aeron infrastructure scaffolding) promoted from Blocked → Planned since its only blocker (T-0119) is now Done. Linear blocked-by chain still holds: T-0121 → [T-0120]; T-0122 → [T-0121]; T-0123 → [T-0121, T-0122]; T-0124 → [T-0123]. No code changes in this pass. Next task ID stays T-0125.
Previous reconcile: 2026-05-21 — twenty-seventh pass: **QFJ → Artio migration spec filed (T-0119 through T-0124).** ADR-024 promoted from "deferred" to "active" — the HA-topology re-open trigger and the T-0115 latency anchor combine to make migration the right next step rather than continuing to shave the QFJ send path. Two-phase plan: **Phase 1 (T-0120 → T-0121 → T-0122) migrates the market-data layer first** (lowest blast radius, best perf proof point: validate the binary-venue 50–200 µs anchor on `MarketDataLatencyIT` before committing the session-layer rewrite). **Phase 2 (T-0123 → T-0124) migrates the session layer (OE + Admin + DropCopy) all-at-once** per ADR-024's "Why big-bang, not gradual" guidance — the warning is against permanent partial migration, not against phased risk-managed sequencing. T-0119 (design / ADR) ships first as the prerequisite for everything else; it includes an external-plugin-support appendix documenting that F-038's `MdFixFormatPlugin` SPI survives the migration with two net simplifications (`frameForSession` and the `PreEncodedRaw*Message` family retire — Artio owns framing) and that external plugin authors do not need their own Artio codegen pipeline (outbound bytes pass through; inbound custom tags use Artio's `OtfFix` on-the-fly decoder via the existing `parseDialectMdReqExtensions` SPI). T-0115 (QFJ writer-thread shave) stays in `## Planned` as a fallback — to be deprioritised or descoped on T-0121 close based on whether the Artio path delivers the latency win. Total estimate: ~21–28 focused sessions, consistent with ADR-024's 19–25 week guidance. T-0120–T-0124 filed under `## Blocked` with linear blocked-by chain. No tasks promoted from `## Blocked` in this pass. Next task ID bumped to T-0125.
Previous reconcile: 2026-05-21 — twenty-sixth pass: **T-0117 closed → BOARD-DONE.md.** F-038 broker-pipeline integration for venue-wide `SystemEvent` matching events — the last T-0110 §10 risk #2 sibling. With T-0117 done, every `MatchingEventCodec` sub-type (`0x01`/`0x02`/`0x03`/`0x04`/`0x05`) is now fully implemented. (a) `MatchingEventCodec` `0x05` slot activated — `encodeSystemEvent(...)` + decode dispatch, `SYSTEM_EVENT_BODY_BYTES = 13` (subType:1 | eventCode:4 | eventTimeNanos:8 — no instrumentId, venue-wide). (b) `MdFixSubscriptionRegistry.uniqueSessionSubscribers()` — new volatile CoW-maintained dedup view holding exactly one `SubscriberSnapshot` per unique session, regardless of how many instruments the session subscribes to. Maintained on subscribe / unsubscribe (only drops when session has no remaining subs) / removeSession. (c) `MdFixEventDispatcher.dispatchSystemEvent` iterates the unique-session view, skips PENDING_SNAPSHOT, encodes via `plugin.encodeTradingSessionStatusBody` once per plugin per dispatch, offers a frame slot with new `MSG_TYPE_TRADING_SESSION_STATUS = 'h'`. (d) `MdFixAcceptorBridge.onSystemEvent` override + `SystemEventFlyweight` — implements `TradingSessionStatusEvent`, applies SBE→FIX 340 mapping at the flyweight (`1 SESSION_START→'4' PreOpen`, `2 SESSION_END→'3' Closed`, `3 MARKET_OPEN→'2' Open`, `4 MARKET_CLOSE→'3' Closed`, `5 MARKET_STATE_CHANGE→'6' RequestRejected`). (e) `RelayMatchingEventPublisher.onSystemEvent` encodes via the codec + publishes `MATCHING_EVENT` frame (instrumentId=0, venue-wide). (f) New `PreEncodedRawTradingSessionStatusMessage` wired into `MdFixWriter.processSlot` mirroring `PreEncodedRawSecurityStatusMessage`. (g) Tests: 2 codec round-trip + reject; 3 bridge (venue-wide one-per-session fan-out, PENDING skip, full SBE→FIX 340 mapping); 1 relay topology end-to-end primary→standby→35=h. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green, no suppressions; `mvn test` green; perf-IT triad (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`, `MarketDataLatencyIT`) — 8/8 pass, no regression vs T-0035/T-0113/T-0116/T-0118 baseline. All 7 acceptance boxes ticked. **F-038 broker-pipeline is now complete for all matching events** — every `MatchingEventListener` callback has an end-to-end primary → relay → standby → FIX wire path. No tasks promoted from `## Blocked`. Next task ID stays T-0119.
Previous reconcile: 2026-05-21 — twenty-fifth pass: **T-0116 closed → BOARD-DONE.md.** F-038 broker-pipeline integration for `Trade` matching events. (a) `MatchingEventCodec` `0x03` slot activated — `encodeTrade(...)` + decode dispatch, `TRADE_BODY_BYTES = 38`. (b) `MdFixAcceptorBridge.onTrade` listener override + new `TradeFlyweight` nested class (allocation-free; `EMPTY_FILL` sentinel for legacy `fill()` accessor). (c) `TradePrintEvent` SPI extended with `default long price()` / `default long quantity()` primitive accessors; `Fix44StandardPlugin.encodeTradePrintBody` reads via the primitives to keep the matching-dispatch path off the `FillEvent` record dereference. (d) `RelayMatchingEventPublisher.onTrade` encodes via the codec + publishes `MATCHING_EVENT` frame (frame `seq` = `tradeId` for monotonic stamping). (e) Tests: 3 codec round-trip + reject; 3 bridge dispatch/skip/no-op; 1 relay topology end-to-end primary→standby→35=X wire-parity; new `MatchingThreadHotPath.fanOutTrade` JMH `@Benchmark`. `HotPathAllocationProfilingIT` updated to loop over all `RunResult`s — both `fanOut` (BookDelta) and `fanOutTrade` clear the `< 1.0 B/op` operational floor. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green, no suppressions added; `mvn test` green; perf-IT triad (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`, `MarketDataLatencyIT`) — 8/8 pass, no regression vs T-0035 / T-0113 / T-0118 baseline. All 7 acceptance boxes ticked. **The only `MatchingEventCodec` sub-type still unsupported is `0x05` (SystemEvent) — T-0117 remains the last open T-0110 §10 risk #2 sibling.** No tasks promoted from `## Blocked`. Next task ID stays T-0119.
Previous reconcile: 2026-05-21 — twenty-fourth pass: **T-0035 closed → BOARD-DONE.md.** Per-instrument `SecurityStatus (35=f)` broadcast shipped end-to-end in a single session per the handoff at `.ai/handoffs/T-0035-security-status-broadcast.md`. (a) SPI widened `tradingStatus()` from `char→int` + new `haltReason()` default; full FIX 326 vocabulary (`HALTED→2`, `CONTINUOUS→17`, `PRE_OPEN→20`, `OPENING_AUCTION→21`, `CLOSING_AUCTION→22`, `POST_CLOSE→18`, `SUSPENDED→9`). (b) `SessionTradingStateCache.addTransitionListener` (CoW listener API). (c) New `SecurityStatusBroadcaster` — push-to-all-logged-in-sessions with per-session opt-out + feature-catalog gate; iterates `MarketAcceptor.loggedInSessionIds()`; builds `quickfix.fix44.SecurityStatus`. (d) New `SecurityStatusRequestHandler` for inbound `35=e` (opt-out semantics, `=0/=1/=2`); wired into `MarketAcceptor.fromApp` post-construction. (e) `35=W` snapshot appends `MDEntryType='f'` row when halted. (f) Halt-reject path verified via 3 new tests on `InstrumentProcessor` (HALTED/SUSPENDED→ExecType=REJECTED; resume accepts). (g) `MarketDataFIXAcceptor` INCREMENTAL reject vocab flipped to canonical `MDReqRejReason=99 + FeatureRejectText`. (h) Feature 034 catalog flip: `SECURITY_STATUS / TRADING_SESSION_STATUS / LULD_STATUS` from `Unimplemented("T-0035")` → `Implemented`; `application-features-full.yml` updated. (i) `HaltLifecycleSystemTest` E2E covers halt→35=f→reject→resume→35=f→fill + full-vocabulary 326 codes. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green, no suppressions; `mvn test` green; perf-IT triad (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`, `MarketDataLatencyIT`) no regression vs T-0113/T-0118 baseline. **7 of 8 acceptance boxes ticked; LULD trigger logic explicitly deferred per handoff §10 (hard-blocked on T-0026 NBB infrastructure)** — this is the single allowed deferral the user authorized up-front via the "execute T-0035 per the handoff" directive; the plumbing (SPI, broadcaster, cache listener, catalog gate, silent-when-disabled posture) is all in place so when T-0026 closes LULD emission flows through unchanged. Sibling annotation on T-0026: closing it unblocks LULD via T-0035's already-shipped plumbing; no additional T-0035 work needed. No tasks promoted from `## Blocked`. Next task ID stays T-0119.
Previous reconcile: 2026-05-21 — twenty-third pass: **T-0035 restructured per CLAUDE.md §"No unilateral decomposition — ship the full acceptance list"** (added today as a durable rule). Previous pass closed "sub-scope A" of T-0035 in-place while leaving sub-scopes B–F open in `## In Progress` — that's the exact partial-completion shape the new rule forbids. Restructure: T-0035 returned to `## Planned` with full original scope intact (annotated with what T-0118 already covered so the broader scope doesn't accidentally redo the broker-pipeline scaffolding). **T-0118** filed in BOARD-DONE.md capturing the codec `0x04` + bridge override + dispatcher + 35=f typed message + relay-channel publish that previously shipped under T-0035's "sub-scope A" annotation; T-0118 closes cleanly with every acceptance box ticked. No code changed in this pass — purely task-ledger restructure. Next task ID bumped to T-0119.
Previous reconcile: 2026-05-20 — twenty-second pass: T-0035 sub-scope A closed in-place (codec `0x04` + bridge + dispatcher + relay publish + IT). All criteria ticked, but T-0035 kept In Progress for sub-scopes B–F. Superseded by twenty-third pass after the no-decomposition rule landed in CLAUDE.md.
Previous reconcile: 2026-05-20 — twenty-first pass: **T-0116 + T-0117 filed under `## Planned`; T-0035 moved to `## In Progress`.** Three siblings of the same gap: the broker pipeline accepts Trade / SecurityState / SystemEvent events from the matching layer but `MatchingEventCodec` reserves the wire sub-types without encoding them, and `MdFixAcceptorBridge` inherits no-op defaults for all three so FIX MD subscribers never receive `35=X MDEntryType=2 (Trade)` / `35=f (SecurityStatus)` / `35=h (TradingSessionStatus)` from matching-layer events. T-0116 covers Trade (codec 0x03 + bridge override + plugin emit-site wire-up); T-0117 covers SystemEvent (codec 0x05 + venue-wide broadcast). T-0035 (already-filed SecurityState) is the implementation pattern the other two will follow; claiming it now. Next task ID bumped to T-0118.
Previous reconcile: 2026-05-20 — twentieth pass: **T-0114 + T-0115 filed under `## Planned`.** Two carry-overs from the T-0110→T-0113 cross-cutting-observations list: T-0114 — full broker → bridge → MdFixWriterPool JMH coverage (T-0112's `BrokerPathBenchmark` stub-replaced bridge+writer with a `BridgeLikeListener` because mockito is test-scope-only; the full path is regression-covered only by `MarketDataLatencyIT` Spring-context). T-0115 — writer-thread send path optimization to push p99 snapshot-rtt from 3.195 ms toward the 50–200 µs binary-venue anchor in `performance-targets.md §4.5`. Both filed because they were called out at T-0113 close but not formally tracked. Next task ID bumped to T-0116.
Previous reconcile: 2026-05-20 — nineteenth pass: **T-0113 closed → BOARD-DONE.md.** Replaced `Thread.sleep(10)` in `MarketDataFIXAcceptor.snapshotDeliveryLoop` with `LockSupport.park`/`unpark`; bridge's `onSubscribe` unparks the snapshot-delivery thread on each enqueue, with a 1-second `parkNanos` heartbeat fallback for lease checks + shutdown. `MarketDataLatencyIT` p99 snapshot-rtt dropped from **15.671 ms → 3.195 ms** (4.9× improvement, within §4.5 tier-1 1–3 ms p99 anchor); subscribe-to-first p99 dropped from 14.435 ms → 1.667 ms (8.7×). No regression on `BrokerPathLatencyIT` or `HotPathAllocationProfilingIT`. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green; `mvn test` all-tests pass. No tasks promoted from `## Blocked`.
Previous reconcile: 2026-05-20 — eighteenth pass: T-0113 filed under `## In Progress`. T-0112's measurements surfaced a p50 snapshot-rtt of 10.184 ms that lines up exactly with the `Thread.sleep(10)` in `MarketDataFIXAcceptor.snapshotDeliveryLoop`. The §4.5 tier-1 FIX MD anchor (1–3 ms p99) was unreachable until that polling tick was replaced with wake-on-pending notification.
Previous reconcile: 2026-05-20 — seventeenth pass: **T-0111 + T-0112 closed → BOARD-DONE.md.** F-037's `MdSbeEventDispatcher` migrated onto the T-0110 `MatchingEventBroker`; old `MarketDataEventListener` interface deleted; `InstrumentProcessor`'s legacy listener slot replaced with a `MatchingEventListener` slot driven by the broker via `broker.asListener()`. Eliminated a regression T-0110 had left in Topology A (no driver for the matching-layer `bookChangedQueue` → snapshots never reached subscribers). T-0112 shipped `BrokerPathBenchmark` (replaces deleted `DeltaPathBenchmark` — 22.81 ns/op for broker fan-out) and validated `MarketDataLatencyIT` end-to-end (`p99 snapshot-rtt = 15.671 ms`, `p99 subscribe-to-first = 14.435 ms`); the load-bearing IT fix was a `SafePluginProxy.lastMdReqIdSpliceOffset()` override (pre-existing T-0109-era bug — proxy inherited the SPI default `-1`, dropping `262=<MDReqID>` off every outgoing 35=W/35=X). Also added `default-dialect: fix.4.4.standard` to `application.yml` so unmapped FIX sessions bind out of the box. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green. No tasks promoted from `## Blocked`. Next task ID stays T-0113.
Previous reconcile: 2026-05-20 — sixteenth pass: **T-0110 closed → BOARD-DONE.md.** F-026 substrate retired in a single session per the locked handoff at `.ai/handoffs/T-0110-relay-channel-plugin-spi.md`. New broker pipeline (`MatchingEventListener` + `MatchingEventBroker` + `MatchingEventCodec`) symmetrically drives Topology A and Topology B/C standby; `RelayMatchingEventPublisher` is the primary's sole output seam. ~13 substrate `.java` files deleted; 4 Spring configs cleaned; `MarketDataFIXAcceptor` stripped from ~770 LoC to 462 LoC. `ChronicleRelayTopologyIntegrationTest` rewritten end-to-end. `HotPathAllocationProfilingIT` (handoff §6) ships with measured `gc.alloc.rate.norm` of ≈10⁻⁴ B/op (matching-dispatch) and ≈10⁻³ B/op (relay-drain) — both well below the 1 B/op operational floor, confirming the hot paths are allocation-free. Full reactor `mvn install` BUILD SUCCESS across all 18 modules with Checkstyle + ErrorProne + NullAway green. Two follow-ups filed under `## Planned`: **T-0111** (F-037 SBE → `MatchingEventListener` migration; the broker took the no-op-slot interpretation per handoff §5) and **T-0112** (perf benchmark rewire — `DeltaPathBenchmark` replacement and `MarketDataLatencyIT` re-validation against the broker path; deferred per handoff §10 risk #3). No tasks promoted from `## Blocked`. Next task ID bumped to T-0113.
Previous reconcile: 2026-05-20 — fifteenth pass: **T-0110 re-scoped to one-session execution per user constraint** ("most direct implementation path to the optimal strategic design; finish in the next session; multi-FIX-dialect + multi-binary-plugin extensibility required; all tests including perf tests must pass"). Sub-scope decomposition removed. Locked design: `MatchingEventListener` interface + `MatchingEventBroker` (array fan-out) + `MatchingEventCodec` (pre-allocated flyweights) — symmetric Topology A and B/C standby; extensible to F-037 SBE and future ITCH/OUCH via additional listeners. F-026 substrate fully deleted in the same session. Allocation-profiling test added to acceptance criteria (JMH `-prof gc` asserting `0 B/op` on matching dispatch + standby relay-drain threads). Complete handoff at `.ai/handoffs/T-0110-relay-channel-plugin-spi.md` — next session reads it end-to-end and executes without re-deliberation. Closes T-0109's deferred items (H.2 `QfjSubscriberSender.sendSnapshot` gut + full `DeltaEncoder`/`SnapshotEncoder` deletion + latency IT re-run, scope permitting). Next task ID stays T-0111.
Previous reconcile: 2026-05-20 — fourteenth pass: **T-0110 filed under `## In Progress` with sub-scope A architectural analysis embedded** (since superseded by the one-session re-scope above).
Previous reconcile: 2026-05-20 — thirteenth pass: **T-0109 closed → BOARD-DONE.md.** F-038 wire activation is end-to-end complete: the per-FIX-subscriber path now runs through `MdFixEventDispatcher` + `Fix44StandardPlugin` + `PreEncodedRawBody*Message` + QFJ `Session.sendToTarget`, gated by the existing `market.md-fix.enabled=true` (production default). All nine sub-scopes A–I closed: (A) architectural analysis, (B) design pass at `substrate-refactor-design.md`, (C) plugin SPI `lastMdReqIdSpliceOffset()` accessor, (D) `PreEncodedRawIncrementalRefreshMessage` + `PreEncodedRawSnapshotMessage` + `PreEncodedRawBodyAssembler`, (E.1–E.5) `FrameSlot` + `MdFixWriter` + dispatcher fan-out + `MdFixSubscriber` + `MdFixEndToEndIT`, (F.1–F.5) `dispatchInitialSnapshotFor` + `MdFixAcceptorBridge` + `MarketDataFIXAcceptor.enableFixMdPlugins` rewire + Spring wiring + `MarketDataFIXAcceptorF038IT`, (G) `MarketDataF026VsF038WireParityIT` + field-group audit, (H) `BookChangeConsumer.encodeAndDispatch` cleanup + AC-28/MIG-5 amendments. `DeltaEncoder` + `SnapshotEncoder` retained permanently for the relay channel per `substrate-refactor-design.md §6`. Three cleanups deferred to a future relay-channel plugin SPI task (H.2 `QfjSubscriberSender.sendSnapshot` gut, H.3 `seg1` retirement, H.4 `BookChangeConsumer.ioDispatcher` ctor-arg removal). Full reactor green: 18 modules, ~70s install, 426 marketdata unit tests + 217 F-038/acceptor/IT tests pass; Checkstyle + ErrorProne + NullAway clean. No tasks promoted from `## Blocked` (T-0092 still blocked by T-0091; T-0078 deferred indefinitely).
Previous reconcile: 2026-05-20 — twelfth pass: **T-0109 sub-scope A complete; substrate refactor scope clarified.** Sub-scope A's exploration uncovered a deeper architectural mismatch than the rescope had assumed: design.md §7's "body-encoder-only cut" was written against a hypothetical F-026 architecture (encoder produces FIX wire bytes that flow to per-session framer). F-026's actual implementation has the encoder produce a substrate-private intermediate (compact binary in `seg2`); `PreEncodedDeltaMessage.buildBody` decodes intermediate and re-encodes per-subscriber FIX bytes via `calculateString` (the F-026 sendRaw mechanism shipped under T-0004 on 2026-04-28). F-038's plugin produces FIX wire bytes directly — incompatible with the substrate's intermediate fan-out. Four resolution options surfaced; user chose the **substrate refactor (Option B, FIX-bytes-with-splice-marker)** path. Sub-scope plan refined: 9 sub-scopes A–I (A complete; B is the design pass; C–H implement; I closes). Estimated 10–14 sessions total. Sub-scope A's deliverable: [`docs/system-design/features/038-fix-market-data-plugins/substrate-refactor-analysis.md`](docs/system-design/features/038-fix-market-data-plugins/substrate-refactor-analysis.md). The QFJ-sendRaw blocker turned out to be largely solved by T-0004's `PreEncodedDeltaMessage.calculateString` mechanism; the remaining design problem is how plugins emit body bytes such that per-subscriber MDReqID injection stays cheap.
Previous reconcile: 2026-05-20 — eleventh pass: **T-0109 rescoped + T-0108 close-out corrected.** When starting T-0109 (F-026 encoder removal), reachability-check via grep revealed the encoders were NOT unreachable — they're still wired into the live `MarketDataAcceptor` / `BookChangeConsumer` path via 4 Spring `@Configuration` classes. `MdFixEventDispatcher` is constructed but **never invoked** (its own javadoc flags it as a P2 skeleton with full fan-out deferred to "P3 / P4"). T-0108 sub-scope E flipped `market.md-fix.enabled=true`, which causes the F-038 beans to construct, but **did not rewire the data flow** — F-026's encoders remain the live wire path. The strangler-fig cut described in design.md §7 is half-done: the new plugin runtime is built but disconnected. T-0109 is now rescoped from "cleanup follow-up" to multi-session feature work: 7 sub-scopes A–G covering seam exploration → dispatcher fan-out → per-session formatId binding → call-site rewire → test verification → encoder deletion + MIG-5/AC-28 retirement → gates. Estimated 5–7 sessions. The T-0108 BOARD-DONE.md entry was amended with a correction note distinguishing "bean construction is active" (what landed) from "data flow uses F-038" (what didn't). Moved T-0109 from `## Planned` to `## In Progress`. Sub-scope A starting now.
Previous reconcile: 2026-05-20 — tenth pass: T-0108 **closed** → BOARD-DONE.md. F-038 is now production-active by default — `market.md-fix.enabled: true` shipped in `application.yml`; `Fix44StandardPlugin` loads via ServiceLoader at boot. **Correction added 2026-05-20:** the close-out claim that "F-038 plugin runtime now boots active by default" referred to bean construction only; the data flow remained on F-026 and T-0109 (rescoped) closes that gap. The tightened sub-scope set (B config-key drift, C+E default-value flip, D doc-only deferral of the migration flag) all landed in a single session on 2026-05-20. T-0109 (F-026 encoder removal cleanup) filed under `## Planned` as sub-scope F's deliverable. Reactor count unchanged at 3,406; all 18 modules build clean. Next task ID bumped to T-0110. The 5 `/design-review F-038` reports (2026-05-19) stay in `docs/reviews/` as historical record — most findings were obviated by the pre-production scope rewrite; the surviving findings (config-key drift, doc default-value mismatch) were folded into sub-scopes B/C and addressed.
Previous reconcile: 2026-05-20 — ninth pass: T-0108 **scope rewritten** after the production-rollback assumption was challenged. Original T-0108 ("F-038 Phase 1 cut-over — default flip + production rollout") was a multi-session strangler-fig playbook designed around protecting in-production F-026 subscribers from F-038 regressions: live-load parity probe, staged rollout, mandatory rollback drills, Rule MIG-5 sequencing. The venue is **not in production** — no live subscribers receive F-026-encoded bytes today — so the rollback safety net was over-engineering. T-0108 is now "F-038 Phase 1 default activation": (B) reconcile config-key naming drift between requirements.md and `MdFixProperties.java`, (C) fix doc default-value mismatch for `market.md-fix.enabled`, (D) add `migration.f026-compat-default` field to `MdFixProperties`, (E) flip `market.md-fix.enabled=true` as the venue default, (F) file F-026 encoder removal as a separate task. The original `cutover.md` draft (sub-scope A as filed) was archived at `docs/archive/2026-05-20-f038-cutover-deferred/cutover.md` with a deprecation note flagging which sections remain reusable (§2 at-logon binding semantic, §3 subscription handoff analysis, §4 divergence taxonomy) and which are scoped to a production audience that doesn't exist (§5 rollout, §5.3 drill, §6 soak-tuned alerts). Most `/design-review F-038` findings (5 reports in `docs/reviews/2026-05-19-*.md`) are obviated by the scope rewrite — the ones that survive are folded into the new sub-scopes B/C/D.
Previous reconcile: 2026-05-19 — eighth pass (board hygiene): T-0108 filed under `## Planned` — F-038 Phase 2 (F-026 → F-038 plugin pipeline cut-over). Design-first task with 7 open cut-over questions to settle before any code lands — strategy / soak / wire-parity-under-load / rollback per Rule MIG-5 / subscription handoff / per-instrument vs global / encoder removal. Multi-session scope including calendar-time soaks; next task ID bumped to T-0109. No tasks moved across columns.
Previous reconcile: 2026-05-19 — seventh pass: T-0101 closed → BOARD-DONE.md. **F-037 Phase 1 follow-up trio complete** (T-0103 → T-0102 → T-0101 all closed in the same session). T-0101 ships the QFJ-FIX acceptor (`MdSbeFixControlPlaneAcceptor` in `market-marketdata.sbe`) that wraps `FixControlPlane` on the wire: parses `35=V SubscriptionRequestType=1/2`, dispatches to `requestSubscribe`/`requestUnsubscribe`, replies with `35=Y` carrying custom tags 10000-10004 on accept or `MDReqRejReason`+`Text` on reject (subscribers distinguish by tag 10000 presence). `MdSbeProperties.ControlPlane.Fix { port=9580, retransmissionPort, sessions[] }` added; Spring `@Bean(initMethod=start,destroyMethod=stop) @ConditionalOnProperty(type=FIX)` registers the acceptor in `MdSbeConfiguration`. Symbol→instrumentId uses the F-026 `DepthCacheStore` scan pattern (identical operator UX). Small semantic improvement to `FixControlPlane.channelsForInstrument` — now returns all of the plugin's channels when the router claims the instrument (was returning only the router-selected one, leaving subscribers blind to the snapshot channel). 6 new unit tests; reactor count 3,400 → 3,406 across 17 modules, BUILD SUCCESS. All 4 wire ACs ticked; AC-5 (end-to-end QFJ initiator IT) covered at the unit tier via a `CapturingAcceptor` send-override pattern (full socket-level IT deferred). F-037 Phase 1 is end-to-end production-ready. The next strategic step is **F-038 Phase 2** — the F-026 → F-038 FIX-MD plugin-pipeline cut-over filed as T-0108 in the next pass (note: F-037 *Phase 2* was already closed as T-0099 on 2026-05-18; F-037 and F-038 are parallel features, not phases of the same migration).
Previous reconcile: 2026-05-19 — sixth pass: T-0102 closed → BOARD-DONE.md. F-037 Phase 1 follow-up #2 shipped: `MarketDataEventListener` (`market-api`) extended with primitive-param `onTrade`/`onSecurityState`/`onSystemEvent` default-noop methods (resolves the module-layering conflict the task body's `MdSbe*`-record signatures would have created — user picked primitive params over moving the records or duplicating them). `MdSbeEventDispatcher` overrides each new method, constructs the corresponding `MdSbe*` record on the single-threaded dispatch path, and maps `TradingState → MdSbeSecurityState` across all 10 matching states. Matching-engine fills emit through a new `TradePrintListener` slot on `ClobMatchingEngine` (separate from `FillPairListener` so the admin bust index doesn't see a widened interface), wired via `InstrumentProcessor.setMarketDataEventListener`. State transitions emit through a new `TransitionListener` slot on `InstrumentStateStore` — single hook covers admin path (`HALT_INSTRUMENT`) and scheduler path (auction phases). 24 new tests across 3 files (14 dispatcher, 5 state-store, 5 engine trade-print); reactor count 3,376 → 3,400 across 17 modules, BUILD SUCCESS. AC-8 + AC-9 + auction-phase AC all ticked. System-event emit sites, auction-uncross fill prints, and reason-code propagation explicitly deferred (out of T-0102 ACs). T-0101 (QFJ-FIX acceptor) is the remaining F-037 Phase 1 follow-up.
Previous reconcile: 2026-05-19 — fifth pass: T-0103 closed → BOARD-DONE.md. F-037 Phase 1 follow-up #1 (smallest of the T-0101/T-0102/T-0103 trio) shipped: `MembershipServiceEntitlements` adapter in `market-marketdata.sbe` replaces the `Entitlements.ALLOW_ALL` permissive default with a `MembershipService`-backed implementation (firm-suspended + session-removed + per-session `allowedInstrumentIds` rules). Adapter registered as a Spring `@Bean @ConditionalOnBean(MembershipService.class)` in `MdSbeConfiguration`; the existing `fixControlPlane` autowire picks it up automatically and falls back to `ALLOW_ALL` when no `MembershipService` is in the context. 16 new tests (13 adapter + 3 wiring); reactor count 3,360 → 3,376 across 17 modules, BUILD SUCCESS. Closes the SBE control plane's "anyone subscribes to anything" security gap; informs the entitlements binding for T-0101 (QFJ-FIX acceptor adapter, next).
Previous reconcile: 2026-05-19 — fourth pass: T-0095 closed → BOARD-DONE.md. Pre-push hook landed; build-and-test.md gained a Local Dev Setup section covering hook activation, IntelliJ Checkstyle setup, and the explicit ratchet list. The dead `errorprone.warnings.only` POM property removed; 5 ErrorProne checks (`ArrayRecordComponent`, `NonAtomicVolatileUpdate`, `UnusedVariable`, `RedundantControlFlow`, `BooleanLiteral`) promoted to `-Xep:Check:ERROR` so the recently-paid-down debt is now a hard gate. CI parity step explicitly deferred (no CI platform chosen yet — F-036 territory). 3,360 tests across 13 modules pass under the new ratchet.
Previous reconcile: 2026-05-19 — third pass: T-0107 closed → BOARD-DONE.md. F-037 alignment with F-038 conventions done across all three planned sub-scopes (class renames with `MdSbe*` prefix, `@Value` → `@ConfigurationProperties` record migration, `MdSbePluginsInfoContributor` parallel to F-038's `MdFixPluginsInfoContributor`). T-0105 superseded and moved to BOARD-DONE.md in the same pass (sub-scope 3 implemented its scope under the unified F-038/F-037 actuator pattern). All 8 pre-existing build warnings closed; reactor is now warning-clean. 3,360 tests across 13 modules, BUILD SUCCESS. The `errorprone.warnings.only` ratchet step in T-0095 is now unblocked.
Previous reconcile: 2026-05-19 — second pass (board hygiene): T-0095 promoted from `## Blocked` to `## Planned` since its only `blocked-by` (T-0094) closed on 2026-05-16; the dependency reconciliation was missed at the time. T-0107 also filed during this session (F-037 alignment with F-038 conventions). No tasks moved to or from `## In Progress`.
Earlier reconcile: 2026-05-19 (T-0106 closed → BOARD-DONE.md. F-038 Phase 1 complete: plugin SPI on market-api, runtime in market-marketdata, Fix44StandardPlugin produces wire-equivalent output to F-026 (AC-4 gate met via Fix44StandardPluginWireParityTest), SessionDialectResolver in market-session with runtime-mutable mapping + default-dialect, MdFixProperties + validator + actuator contributors in market-app. Plugin runtime is build-complete but dormant by default (`market.md-fix.enabled=false`); F-026 wire path remains untouched (Rule MIG-5 rollback safety). 32 new tests across market-api / market-marketdata / market-session / market-app; full suite green.)
Previous reconcile: 2026-05-18 (T-0106 moved to In Progress — F-038 Phase 1 implementation begins. Plan: P1 (market-api SPI) → P2 (marketdata skeleton) → P3 (CoW SubscriptionRegistry) → P4 (IoThread frame queue + PENDING_SNAPSHOT state) → P5 (SessionDialectResolver) → P6 (Fix44StandardPlugin strangler extract) → P7 (MdFixProperties + actuator + metrics) → P8 (AC-4 wire-diff parity IT — the Phase 1 close gate) → P9 (back-pressure parity) → P10 (lifecycle IT corpus). T-0106 was filed and started the same day after F-038 design completion. Earlier today: T-0099 closed (F-037 Phase 2 complete, AC-11/12/13 met); T-0100 unblocked into Planned; T-0104 closed.)

Outstanding tasks for the market trading platform. Each task is one heading block — column membership (Planned / In Progress / Blocked / Done) is determined by which `##` heading a task appears under, not by a status field.

**Tooling one-liners**

```bash
# All tasks touching a component
grep -B2 "C-MATCH" BOARD.md | grep "^### T-"

# What is blocked and on whom
awk '/^## Blocked/,/^## Done/' BOARD.md | grep -E "^### T-|blocked-by:"

# Critical-path work in flight
awk '/^## In Progress/,/^## Blocked/' BOARD.md | grep -E "^### T-|tags:"
```

Completed feature history is in git log and [`docs/tech-design/features/`](docs/tech-design/features/).

---

## In Progress

---

### T-0018 RFS (Request for Stream) market model — design and feature definition

id: T-0018
feature: none (new feature, number TBD in design)
component: C-RFQ, C-SESSION, C-APP
tags: rfs, design, fx, structured-products
blocked-by: []
created: 2026-04-29
updated: 2026-04-29

The platform currently supports two execution models: CLOB (continuous limit order book) and RFQ (discrete request-for-quote with a timed dealer window). Neither fits markets that operate on a **Request for Stream (RFS)** model — such as FX spot, FX forwards, structured options, and certain fixed-income instruments — where a requester establishes a live streaming relationship with one or more liquidity providers and may execute against continuously refreshed prices at any time during the stream's lifetime.

RFS is fundamentally different from the existing RFQ in ways that affect every layer:
- **RFQ**: one request → dealers submit a single quote each within a timed window → requester picks one → stream ends
- **RFS**: one request → invited dealers continuously stream refreshed bid/offer prices → requester may hit at any moment → stream persists until expiry, cancellation, or full fill

This task requires requirements discovery and full design work before any implementation. The scope of the design phase includes determining which specific market types are in scope, the FIX protocol sequences that model the workflow, what new engine and infrastructure components are required, and how they integrate with existing layers.

**Market types to scope in design**

- **FX spot / forwards**: bilateral streaming prices from one or more banks for a given notional and currency pair; requester hits the best available rate; covers both competitive (multi-LP) and single-LP modes
- **Structured options**: requester describes a payoff (potentially multi-leg); dealers stream indicative and/or firm prices; execution triggers an OTC trade record
- **Other candidates** (to be assessed in requirements): interest rate swaps, credit derivatives, FX NDFs, commodity swaps

The design must determine which market types share enough mechanics to be served by a common RFS engine vs. which require distinct engine variants.

**Key differences from existing RFQ that must be resolved in design**

| Dimension | Existing RFQ | RFS |
|-----------|-------------|-----|
| Quote lifecycle | Single quote per dealer per request | Continuous stream of refreshed quotes |
| Window model | Timed window; quotes collected, then presented | No window; quotes available immediately and updated on each refresh |
| Execution timing | Requester chooses after window closes | Requester may hit at any time; race with LP quote refresh |
| Quote staleness | N/A (quotes live until window closes) | Stale quotes (not refreshed within TTL) must be marked untradeable |
| Partial execution | Not supported in current design | LP may stream against partial remaining notional |
| Instrument definition | Static instrument ID from config | FX/structured markets often use dynamically-specified instruments (currency pair + tenor + strike); not in `InstrumentRegistry` |
| Participant role | Requester vs. Dealer (FIX port B for RFQ) | Same roles, but LP/dealer connectivity model differs (high-frequency refresh rate) |
| Market data | Quote prices are private to requester | Mid/reference prices may be published; streaming quotes are never public |

**FIX protocol design questions**

FIX 4.4 has partial RFS support. The design must choose and specify the complete message sequence:

- `QuoteRequest (35=R)` with `SubscriptionReqType=1` (Snapshot+Updates) is the natural request message but its interaction with the existing `QuoteRequest` RFQ path must be clearly separated — `SubscriptionReqType` vs. a new `TradingMode` on the instrument, or a separate port
- `Quote (35=S)` streaming from dealer to venue and venue to requester — refresh cadence, TTL, and `QuoteCondition` fields for firm vs. indicative
- Execution: hitting a streaming quote may use `QuoteResponse (35=AJ)` with `QuoteRespType=1 (Hit/Lift)` or `NewOrderSingle (35=D)` referencing a `QuoteID`; the choice affects fill confirmation semantics
- LP quote rejection / cover check: if an LP's quote has moved between the hit and its processing, the LP may reject; the venue must handle the "deal blown" case and notify the requester
- Stream termination: `QuoteCancel (35=Z)` from requester; expiry; LP withdrawal

**Engine design questions**

- Should `RfsEngine` be a new engine within `market-rfq`, an extension of `RfqEngine`, or a separate `market-rfs` module? The existing `RfqProcessor` pool pattern (fixed-size pool, one processor per active RFQ) may apply but the per-stream state machine is substantially different.
- For structured options with dynamically-defined payoffs, the instrument identity is not a static ID — it is the payoff description itself. The `InstrumentRegistry` and routing layer must accommodate ad-hoc instrument specs or the engine must handle them specially.
- Quote refresh at FX rates (tens of updates per second per LP, thousands of active streams) creates throughput demands that the current RFQ message path (sequenced through the command log) may not satisfy. The design must decide whether RFS quote updates are sequenced and durable or handled in a separate lower-latency path, and what the HA implications are.
- LP connectivity: LPs streaming at high frequency may need a dedicated FIX port or a different transport (e.g., a dedicated LP feed port separate from the requester-facing port) to avoid HOL blocking between slow requesters and fast-refreshing LPs.

**Integration questions**

- How does an RFS trade price interact with `LastTradePriceCache` and CLOB stop-order triggers? (The existing RFQ already isolates its fills — Rule RF-TM. RFS should follow the same principle.)
- Does an RFS stream for an instrument that also has a CLOB book share the same `InstrumentProcessor`, or is the RFS engine fully decoupled from the CLOB engine?
- Admin API: stream inspection, LP quote monitoring, force-cancel stream, LP suspension.
- Drop copy: RFS fills must appear in the drop-copy feed.
- Audit trail: streaming quote events and execution records must be auditable.

**Design deliverables**

- `docs/system-design/features/NNN-rfs-engine/requirements.md` — market types in scope, participant roles, stream lifecycle state machine, FIX message sequence, quote staleness model, execution semantics (optimistic vs. deterministic fill), partial-fill behaviour, HA requirements, acceptance criteria
- `docs/system-design/features/NNN-rfs-engine/design.md` — engine architecture, LP quote routing, stream registry, quote TTL management, execution path, cover-check handling, dynamic instrument support, market-data isolation, integration with session/admin/drop-copy/audit layers
- `docs/tech-design/features/NNN-rfs-engine.md` — Java class design: `RfsEngine` or `RfsProcessor` pool, `StreamRegistry`, `LpQuoteStore`, changes to `SessionDispatcher` and FIX acceptor wiring, new FIX message handlers, `InstrumentRegistry` extension for ad-hoc payoffs, config schema

- [ ] Produce requirements.md: determine in-scope market types; specify stream lifecycle state machine; select and document FIX message sequence; define quote staleness, partial-fill, and cover-check semantics; enumerate all acceptance criteria
- [ ] Produce design.md: engine architecture choice (new module vs. extend market-rfq); LP connectivity model; dynamic instrument handling; quote throughput and HA strategy; integration contracts with all affected layers
- [ ] Produce tech design: Java class design, module boundaries, config schema, FIX handler additions
- [ ] Design review: confirm FIX message sequence is unambiguous and separable from existing RFQ path
- [ ] Design review: confirm quote-refresh throughput approach meets low-latency requirements without compromising sequencer durability guarantees

---

### T-0017 Sparse instrument universe — on-demand engine pool and distributed assignment

id: T-0017
feature: none
component: C-MATCH, C-SESSION, C-APP
tags: scalability, design
blocked-by: []
created: 2026-04-29
updated: 2026-04-29

The current design eagerly creates one `InstrumentProcessor` (and one pinned matching thread) per configured instrument at startup. Thread count grows linearly with instrument count (`N_instruments + constant overhead`), and all book/pool state is pre-allocated regardless of trading activity. This is untenable for markets with large instrument universes (thousands to tens of thousands of listings) where only a small fraction trade at any given time.

This task requires new system and tech design before any implementation. All acceptance criteria below are design deliverables.

**Problem statement**

- Startup with 10 000 instruments is impractical: thread-per-instrument creates scheduling pressure and exhausts stack memory.
- Memory for pre-allocated order book data structures (order pool, stop list, delta buffers, depth cache entries) is wasted on idle instruments.
- Static routing (`instrumentId % shardCount` or explicit `shard-id` in config) is fixed at boot and cannot adapt as instruments activate/deactivate.
- Multi-process deployments (Topology D/E with multiple matching engine processes) need a coordination protocol to ensure an instrument is handled by exactly one process at a time, and that the session layer routes orders to the right process.

**Proposed model (to be validated by design)**

1. **Warm engine pool**: a fixed-size pool of fully-initialised but unassigned `InstrumentProcessor` instances — order book allocated, thread started, in a blocking-wait state. Pool size is a deployment parameter (`market.matching.engine-pool-size`). First-order arrival for an idle instrument claims a slot from the pool; if the pool is exhausted, the incoming order is queued or rejected per configured overflow policy.

2. **Assignment registry**: a durable, consistent store mapping `instrumentId → (matchingProcessId, processorSlot)`. In single-process deployments (Topology A/B) this is in-memory with snapshot persistence. In multi-process deployments (Topology C+) this requires a distributed store (etcd, or a purpose-built leader-coordinated registry) to prevent two processes from simultaneously claiming the same instrument.

3. **Claim protocol**: when a process receives an order for an unassigned instrument it attempts a compare-and-swap claim in the assignment registry. If the claim succeeds it dequeues a warm engine, binds the instrument to it, and resumes order processing. If another process won the race the order is forwarded (or the session layer's routing table is updated to redirect future orders).

4. **Routing table propagation**: the session/order-entry layer maintains a routing table keyed on `instrumentId`. When an assignment is created or migrated, the change is broadcast (via `AdminBroadcastChannel` or a dedicated instrument-routing channel) so all session-layer instances update their routing without restart.

5. **Idle eviction**: an instrument that has received no orders for a configurable quiet period (`market.matching.engine-idle-evict-seconds`) is considered inactive. Its engine snapshots state (open orders, stop list), releases the warm-pool slot back, and the assignment registry entry is cleared. If open orders exist, eviction is deferred until the book is empty (or an explicit drain-and-evict admin command is issued).

6. **Pool overflow**: when the pool is exhausted and a new instrument activates, the configured overflow policy applies: `REJECT` (return FIX `BusinessMessageReject` to the submitter), `QUEUE` (hold the order until a slot frees), or `EVICT_OLDEST_IDLE` (forcibly evict the longest-idle active engine, snapshot its state, and claim its slot).

**Key design questions to resolve**

- What constitutes "warm" state, and what is the minimum initialisation cost to bind an instrument to a warm engine (vs. cold-start)?
- How does the assignment registry behave across process restarts — does a restarting process reclaim its previous assignments, or does it start fresh?
- How is the routing table kept consistent between session-layer instances during the claim race window?
- Does idle eviction interact with stop-order triggers or GTD expiry that may arrive after the instrument is considered idle?
- What are the SLA implications of the first-order latency when claiming from a warm pool vs. the current eager-allocation path?

**Design scope**

- `docs/system-design/features/NNN-sparse-instruments/requirements.md` — domain model, capacity model, failure modes, acceptance criteria
- `docs/system-design/features/NNN-sparse-instruments/design.md` — assignment registry contract, claim protocol, routing propagation, eviction lifecycle state machine, overflow policies
- `docs/tech-design/features/NNN-sparse-instruments.md` — Java class design: `EnginePool`, `InstrumentAssignmentRegistry`, `AssignmentClaim`, changes to `MdSbeInstrumentRouter`, `SessionDispatcher`, `AdminBroadcastChannel` usage, config schema additions

Implementation is a follow-on task, blocked on completed and reviewed design documents.

- [ ] Produce `requirements.md`: capacity model, failure modes, acceptance criteria, topology matrix (A/B/C/D)
- [ ] Produce `design.md`: assignment registry contract, claim protocol (CAS semantics), routing propagation mechanism, eviction state machine, overflow policies
- [ ] Produce tech design: `EnginePool`, `InstrumentAssignmentRegistry`, `AssignmentClaim` Java class designs; changes to `MdSbeInstrumentRouter` and `SessionDispatcher`; config schema (`engine-pool-size`, `engine-idle-evict-seconds`, overflow policy)
- [ ] Design review: confirm the claim protocol is race-free under concurrent first-order arrival from multiple session-layer instances
- [ ] Design review: confirm eviction is safe in the presence of in-flight commands already sequenced but not yet applied

---

## Planned

---

### T-0132 Add ArtioFixTranslator sibling class

id: T-0132
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP
tags: artio, fix-engine, migration, session, codec, translator, t-0128-sub-1, t-0123-sub-2
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Origin.** First sub-task of the T-0128 decomposition. On 2026-05-24, T-0128's filed scope (~2,646 LoC production + ~3,140 LoC test mirror across 6 classes) was assessed as too large for one session at execution start; the user authorised the split per CLAUDE.md §"No unilateral decomposition". T-0132 isolates the `FIXTranslator` mirror — the largest single piece (1,618 LoC production + ~2,150 LoC tests across 7 sibling test files).

**Scope**

- Add `ArtioFixTranslator` to `market-session/src/main/java/com/soliscode/market/session/` as a package-private new-class sibling to `FIXTranslator` (per `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1).
- Mirror all 8 `translate*` methods:
  - `translateNewOrder` (35=D) — heaviest; OrdType derivation, TimeInForce normalisation, ExecInst handling, auction-window suspend logic, peg-price-type mapping.
  - `translateCancel` (35=F).
  - `translateCancelReplace` (35=G).
  - `translateMassCancelRequest` (35=q) → `MassCancelRequestDescriptor`.
  - `translateQuoteRequest` (35=R) → `RfqCommand`.
  - `translateQuote` (35=S) → `RfqCommand`.
  - `translateQuoteCancel` (35=Z) → `RfqCommand`.
  - `translateQuoteResponse` (35=AJ) → `RfqCommand`.
- Mirror the static helpers (`parseFixOrdType`, `deriveOrderType`, `toFixedPoint`, `mapPegPriceType`, `mapAuctionOrdTypeAndTifToInternal`, …) — pure functions reused by the translate methods.
- Mirror the `RejectionCallback` interface usage — Artio side uses the same interface.
- Mirror the `buildCancel` and `clearRfqMapping` public helpers.
- Add mirror test classes under `market-session/src/test/java/.../`:
  - `ArtioFixTranslatorNewOrderTest` (mirror of `FIXTranslatorNewOrderTest`, ~335 LoC).
  - `ArtioFixTranslatorCancelReplaceTest` (~322 LoC).
  - `ArtioFixTranslatorExecInstTest` (~422 LoC).
  - `ArtioFixTranslatorMassCancelTest` (~139 LoC).
  - `ArtioFixTranslatorRfqTest` (~330 LoC).
  - `ArtioFixTranslatorAuctionTifTest` (~278 LoC).
  - `ArtioFixTranslatorSuspendTest` (~274 LoC).
- The mirror tests exercise the same scenarios, swapping the test-input construction from `quickfix.Message` → Artio decoders fed with byte buffers (use the `quickfix.fix44.*` message-builder helpers to *produce* the bytes, then feed those bytes into the Artio decoder — keeps the test scenario coverage 1:1).

**Acceptance**

- [ ] `ArtioFixTranslator` ships as a package-private sibling class to `FIXTranslator`; same package, same javadoc style; no Spring annotations.
- [ ] All 7 mirror test classes ship and pass; each scenario in the QFJ-side test has a matching scenario in the Artio-side test.
- [ ] No production wiring changes at acceptor / session level — `MarketAcceptor` continues to inject the QFJ `FIXTranslator`.
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.

**Out of scope**

- Outbound builders (`ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `KillSwitchNotifier`) and SecurityStatus pair — T-0133.
- Acceptor wiring — T-0129.

**Estimate**

~2–3 sessions.

**Related**

- T-0128 (umbrella, Blocked on this + T-0133): the parent decomposition.
- T-0123 (grand-umbrella, Blocked).
- T-0127 (Done): `session-coexistence-shim.md` defines the sibling-class pattern.
- T-0133 (Blocked on this): sibling task for the outbound builders + SecurityStatus pair.

---

### T-0114 BrokerPathBenchmark — full broker → bridge → MdFixWriterPool JMH coverage

id: T-0114
feature: F-038 (FIX Market Data Plugins)
component: C-MARKETDATA, C-TEST
tags: market-data, performance, jmh, perf-regression, post-t-0110-cleanup
blocked-by: []
created: 2026-05-20
updated: 2026-05-20

**Origin.** T-0112 shipped `BrokerPathBenchmark` measuring `broker → DepthCacheUpdater + BridgeLikeListener` at 22.81 ns/op. The "BridgeLikeListener" is a stand-in that mirrors the bridge's cache lookup + symbol read but stops short of the real `MdFixAcceptorBridge` + `MdFixEventDispatcher` + `MdFixWriterPool.drainPending()` invocation. T-0112's BOARD-DONE entry notes the reason: mockito is test-scope, JMH's annotation processor only runs on `src/main/java`, so a benchmark in main code cannot easily stand up a real `MdFixPluginRegistry`. The full path is regression-covered today only by `MarketDataLatencyIT` (Spring context, real QFJ sockets) — which mixes in Spring boot time, QFJ session overhead, and inter-iteration parks. A targeted JMH benchmark would give a much cleaner per-event number for the full broker → wire-ready path.

**Scope**

- Build a non-mockito test fixture for `MdFixPluginRegistry` in `market-marketdata/src/main/java` (e.g. a `TestMdFixPluginRegistry` static helper or a builder) that wires `Fix44StandardPlugin` + the minimal `DictionaryMerger` / `AdminEventQueue` / `AdminEventWriterThread` / `RegistryConfig` set the real registry needs. This is non-trivial — the registry's `start()` requires real merged dictionaries; tests today take the mockito shortcut to bypass.
- Or: move the JMH `@Benchmark @State` class into `market-perf-tests/src/test/java/...` and re-wire the JMH annotation processor for the testCompile phase so `META-INF/BenchmarkList` lands in `target/test-classes`. (Earlier exploration in T-0112 showed this needed maven-compiler-plugin annotation-processor config changes — feasible but invasive.)
- Either way, the new benchmark exercises `broker.onBookDelta` → `DepthCacheUpdater` + real `MdFixAcceptorBridge.onBookDelta` → `MdFixEventDispatcher.dispatchIncrementalRefresh` → `MdFixWriterPool.writerFor(session).drainPending()` (sink is a discarding `MdFixMessageSink`).
- Target both BookDelta and BookChanged paths.

**Acceptance**

- [ ] New `FullBrokerPathBenchmark` (or extension of existing `BrokerPathBenchmark`) reports ns/op for the full primary-side hot path through the writer pool drain, exclusive of socket I/O.
- [ ] Runs under `mvn -pl market-perf-tests verify -Dskip.perf.tests=false -Dit.test=...`.
- [ ] Static-analysis gates green.
- [ ] No regression on existing perf ITs (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`, `MarketDataLatencyIT`).

**Out of scope**

- Tightening the latency itself — that's T-0115.

**Related**

- T-0112 (Done 2026-05-20): introduced the stub `BridgeLikeListener` benchmark; called this out as a coverage gap.
- T-0115: tighter writer-thread perf work; benefits from this benchmark to measure progress.

---

### T-0100 F-037 Phase 3 — SBE MD multi-format (TCP fallback + REST control plane + sharded channels)

id: T-0100
feature: F-037 (SBE Market Data Feed)
component: C-MARKETDATA, C-TEST
tags: market-data, sbe, tcp, rest, sharded, plugin-spi, feature-037, phase-3
blocked-by: []
created: 2026-05-17
updated: 2026-05-18

**Origin.** Phase 3 of F-037. Lands the multi-format / multi-transport story the plugin SPI was designed for. Required for deployments that can't use multicast (cloud environments without IGMP) and for third-party plugin ergonomics (a reference REST control plane + a reference sharded-channel plugin demonstrate the SPI for external authors).

**Scope (Phase 3 multi-format)**

- **TCP fallback plugin** (in-tree, second SBE plugin): emits the same SBE bytes as the multicast default, framed with a 4-byte length prefix, on TCP-per-subscriber. Reuses `SbeDefaultPlugin`'s encoder; differs only in `MdSbeChannelBinding` (TCP listener instead of Aeron publication). `market.md-sbe.tcp-fallback.{enabled,port}` configuration.
- **REST control plane plugin** (in-tree, second control-plane implementation): POST `/md-sbe/subscribe` with auth token + instrument list; reply includes multicast group / TCP port info. Reuses Spring's existing REST stack.
- **Reference sharded-channel plugin** (in-tree, demonstrates sharded routing for third-party authors): emits each instrument-ID range on a distinct Aeron channel. Used in `SbeMdShardedIT` to validate the SPI's instrument-routing flexibility.
- **Reference test-plugin module** (`market-marketdata-test-plugin/`): a deliberately-trivial plugin (e.g., `formatId="testplugin"`, schemaVersion=1, emits a single message type) that ships in a separate jar to validate `ServiceLoader` discovery + plugin isolation (Rule PLG-6).
- **Third-party plugin authoring guide**: `docs/system-design/features/037-sbe-market-data-feed/third-party-plugin-guide.md` walks an external author through implementing `MdSbeFormatPlugin`, packaging the jar, registering via `META-INF/services/`.

**Acceptance criteria** (cross-referenced in `requirements.md`):

- [ ] AC-14: TCP fallback plugin emits the same SBE bytes as the multicast plugin, framed with a 4-byte length prefix.
- [ ] AC-15: REST control plane plugin accepts POST with subscribe details; replies with multicast group / port info.
- [ ] Reference sharded-channel plugin emits on per-instrument-range Aeron channels; subscribers receive only their range.
- [ ] Test-plugin module is discoverable via `ServiceLoader` and runs alongside the in-tree default; an integration test validates both plugins fire on the same matching event.
- [ ] Third-party plugin authoring guide published; cross-referenced from `_index.md`.

**Unblock (2026-05-18).** T-0099 closed — all of Phase 2 (A/B, snapshot refresh, TCP retransmission) is the prerequisite. T-0100 is now runnable.

**Related**

- T-0098, T-0099 (Phase 1 + 2 prerequisites — both Done).
- F-037 design + requirements: `docs/system-design/features/037-sbe-market-data-feed/`.

---

### T-0074 Measure dev-hardware SLOs — RFQ (§4.6)

id: T-0074
feature: F-011 (RFQ)
component: C-RFQ, C-SESSION, C-TEST
tags: performance, slo, latency, measurement, rfq
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware measurements for the RFQ SLIs in `performance-targets.md` §4.6. RFQ has a different latency shape than CLOB — window-bounded, dealer-response-dominated. Update §9.

**SLIs in scope**

- §4.6 QuoteRequest → QuoteRequestAck
- §4.6 Window-close compliance tolerance
- §4.6 Dealer Quote → requester view
- §4.6 Quote selection (`35=AJ`) → TradeCaptureReport

**Approach**

- New `RfqLatencyIT` with one requester client + N=3 dealer clients.
- Captures the four SLIs via timestamped messages (the existing `rfqIdToQuoteReqId` tracking in `FIXTranslator` is the natural correlation point; reuse it).
- Run 20 RFQ cycles after warmup; aggregate latencies.

**Acceptance criteria**

- [ ] `RfqLatencyIT` runs cleanly.
- [ ] All §4.6 dev SLOs met.
- [ ] `performance-targets.md §9` updated.
- [ ] Window-close compliance verified (no overshoot beyond the configured tolerance).

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0075 Measure dev-hardware SLOs — drop-copy (§4.7)

id: T-0075
feature: F-017 (drop-copy)
component: C-SESSION, C-AUDIT, C-TEST
tags: performance, slo, latency, measurement, drop-copy
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware measurement for the drop-copy fan-out SLI in `performance-targets.md` §4.7. Single SLI but worth its own task because the test scenario is distinct (cross-session same-firm). Update §9.

**SLI in scope**

- §4.7 Trade fan-out latency (primary `35=8 ER (Trade)` → corresponding firm DC session `35=AE TradeCaptureReport`)

**Approach**

- New `DropCopyFanOutLatencyIT`:
  - Logs in two sessions for the same firm — one as ORDER_ENTRY, one as DROP_COPY.
  - Submits 100 crossing orders to generate fills.
  - For each fill, records `t_oe_er_arrival` (OE session `fromApp(35=8 Trade)`) and `t_dc_tcr_arrival` (DC session `fromApp(35=AE)`). Delta is the fan-out latency.
- Run 500 fills after warmup; aggregate p50 / p99.

**Acceptance criteria**

- [ ] `DropCopyFanOutLatencyIT` runs cleanly.
- [ ] §4.7 dev SLO met.
- [ ] `performance-targets.md §9` updated.

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0076 Measure dev-hardware SLOs — failover and recovery RTO (§4.9)

id: T-0076
feature: F-012, F-013, F-014, F-015 (HA features)
component: C-SESSION, C-MATCH, C-MARKETDATA, C-AUDIT, C-TEST
tags: performance, slo, rto, measurement, ha, failover
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware RTO measurements for the failover and recovery SLIs in `performance-targets.md` §4.9. These exercise Topology B/C container-test infrastructure. Update §9.

**SLIs in scope**

- §4.9 Planned session-layer rolling deploy
- §4.9 Unplanned session-layer crash
- §4.9 Unplanned matching-layer failover (etcd lease loss)
- §4.9 Unplanned market-data failover
- §4.9 Audit catch-up after outage
- §4.9 End-to-end RTO (matching layer crash)

**Approach**

- Extend `market-container-tests` to emit structured RTO timings for each failover scenario. Key events: lease loss, standby promote, recovery-replay complete, FIX acceptor open, first command processed.
- New `FailoverRtoIT` runs each scenario in sequence (with venue cooldown between), captures the six timings, validates against the §4.9 dev SLOs.
- Submit a small steady load (50/s) during failover so the test can verify "first order from any participant processes normally" as the end-of-RTO definition.

**Acceptance criteria**

- [ ] Each scenario runs cleanly in container tests.
- [ ] All §4.9 dev SLOs met.
- [ ] `performance-targets.md §9` updated; the RTO formula in `architecture.md §3.7.6` validated against the measurements.
- [ ] Any unmet RTO logged with a breakdown of the dominant phase (lease detection, replay, FIX reopen, first-order processing).

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs. Largest measurement task — failover scenarios are time-expensive.

---

### T-0077 Measure dev-hardware SLOs — throughput (§5)

id: T-0077
feature: none
component: C-MATCH, C-SESSION, C-TEST
tags: performance, slo, throughput, measurement
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Capture dev-hardware throughput measurements for the SLIs in `performance-targets.md` §5. Largely reuses the existing JMH `BenchmarkHarness` (per `benchmark-spec.md`) plus a few new scenarios for per-session and aggregate limits. Update §9.

**SLIs in scope**

- §5 Per-instrument matched orders/sec (SC-10) — already implemented in `BenchmarkHarness`
- §5 Per-session inbound orders/sec — new scenario
- §5 Aggregate inbound orders/sec (across all sessions, all instruments) — new scenario
- §5 Concurrent active sessions — capacity probe, not a benchmark
- §5 Concurrent live orders — capacity probe
- §5 Incremental MD subscribers per instrument — capacity probe

**Approach**

- Run existing `BenchmarkHarness` SC-10 scenario; capture matched-orders/sec p50 number.
- Add a per-session throughput scenario: one session submits orders as fast as the inbound queue accepts; measure sustained accepted-rate over 30 s.
- Add an aggregate-throughput scenario: N=10 sessions × 10 instruments; sustained rate over 60 s.
- Capacity probes (sessions, live orders, MD subscribers): scripted ramps that find the breakeven point where p99 latency exceeds the §4.3 SLO. Stop at that point and record the count.

**Acceptance criteria**

- [ ] Each scenario run cleanly with stable numbers (CV < 10% across 3 runs).
- [ ] All §5 dev SLOs met.
- [ ] `performance-targets.md §9` updated.
- [ ] Capacity probe results recorded as "max sustainable on the measured environment".

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs.

---

### T-0026 Short-sale marking and Reg-SHO uptick rule

id: T-0026
feature: none
component: C-SESSION, C-MATCH
tags: regulatory, short-sale, fix, pre-trade
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

`FIXTranslator` currently rejects any `Side` (tag 54) other than `1=Buy` or `2=Sell`. US equity venues require `Side=5 (SellShort)` and `Side=6 (SellShortExempt)` and must enforce the Reg SHO short-sale price test (Rule 201 — alternative uptick: short sales not permitted at or below the NBB once a 10% trigger has fired).

**Scope**
- Translator: accept Side=5 and Side=6; carry through `MatchingCommand` audit-enrichment fields.
- `OrderContext` / `MutableOrderContext`: persist short-sale flag (audit + drop-copy require it).
- `PreTradeValidator`: short-sale price-test gate. Inputs: per-instrument trigger state (`shortSaleRestricted: bool`, set when close-to-close drop ≥ 10%), reference NBB. Reject limit short sales priced ≤ NBB; reject market short sales when restricted.
- New per-instrument flag in `SecurityStatus` broadcast (35=f, tag 326 SecurityTradingStatus = `23 ShortSellRestriction`) so participants see when restriction is active.
- Trigger lifecycle: trigger fires at the moment a transaction prints ≥10% below previous close; restriction lasts the rest of the day plus the next session.

**Design questions**
- Where does the trigger evaluator live — `market-matching` (closest to last-trade-price) or a new `market-regulation` cross-cutting component?
- How does the restriction propagate across topologies B/C? Reuse `AdminBroadcastChannel` or a dedicated regulation channel?
- Does the restriction apply to RFQ/RFS short sales too, or only CLOB?

- [ ] Requirements + design under `docs/system-design/features/NNN-short-sale-regulation/`
- [ ] Tech design: `ShortSaleRestrictionRegistry`, trigger evaluator, validator gate
- [ ] `FIXTranslator` accepts Side=5/6; round-trips on `ExecutionReport` and `TradeCaptureReport`
- [ ] Validator gate: limit short ≤ NBB rejected when restricted; tested with synthetic NBB feed
- [ ] `SecurityStatus` (35=f) emits restriction state per instrument
- [ ] System test: trigger fires after 10% drop; subsequent short rejected; non-short on same instrument unaffected

**T-0035 cross-link (2026-05-21):** closing T-0026 unblocks LULD emission via T-0035's already-shipped plumbing. The plugin SPI (`int` 326 + `haltReason`), the `SessionTradingStateCache` transition listener, the `SecurityStatusBroadcaster`, and the feature-catalog gate `featureSet.supports(MarketDataFeature.LULD_STATUS)` are all in place; when T-0026's NBB reference data lands, LULD transitions fan through unchanged. No additional T-0035 work needed.

---

### T-0027 Self-Match Prevention and wash-trade controls

id: T-0027
feature: none
component: C-MATCH, C-SESSION
tags: regulatory, smp, wash-trade, pre-trade
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

The matching engine has no concept of self-match prevention. Two orders from the same firm (or same SMP key) that would otherwise cross must be prevented from trading against each other. CME, ICE, Nasdaq, and most equities venues require this; it is also a regulatory expectation under MiFID II / FINRA wash-trade rules.

**Scope**
- New FIX tags on inbound `35=D` and `35=G`: `SelfMatchPreventionID` (tag 7928) and `SelfMatchPreventionInstruction` (tag 8000 / 2362 — venues differ; design must pick).
- Three SMP actions are standard:
  - **Cancel Newest (CN)**: incoming aggressor is cancelled; resting order untouched.
  - **Cancel Oldest (CO)**: resting order is cancelled, removed from book; aggressor proceeds against the next price level.
  - **Cancel Both / Decrement-And-Cancel (DC)**: both sides have their qty decremented by the smaller; remainder behaviour configurable.
- `OrderBook` lookup must check SMP key on the contra side before each match; default key is firmId, but participants can override per-order.
- Wash-trade post-trade detection (looser than SMP — covers cases where SMP wasn't requested): identify pairs where same legal entity is both sides via `TradeCaptureReport` audit pass; flag for compliance.

**Design questions**
- Storage of SMP key on `MatchingCommand`: 8-byte field on the SBE message, or look up by firmId on the matching side from `OrderContextStore`?
- Allocation cost of SMP-cancel ExecutionReports — must remain on the hot path with no allocation per check (most checks miss).
- Cross-instrument wash detection: out of scope for SMP (which is per-book) but in scope for compliance reporting?

- [ ] Requirements + design + ADR for SMP semantics (which actions supported, default, key composition)
- [ ] SBE schema: add `smpKey` and `smpAction` to `MatchingCommand`; codegen
- [ ] `OrderBook` match loop: check SMP key against contra side; emit cancellation per configured action
- [ ] `FIXTranslator`: accept tags 7928 + 2362 on 35=D/35=G
- [ ] `ExecutionReport` carries SMP-cancel reason (tag 378 ExecRestatementReason or tag 58 Text)
- [ ] System test: same firm crossing — verify all three actions (CN, CO, DC) yield correct fills/cancels
- [ ] Compliance pass: post-trade wash-trade detector flagging same-LEI both sides
- [ ] Feature 034 catalog gating in matching engine: `InstrumentProcessor` consults `featureSet.supports(PreTradeFeature.SELF_MATCH_PREVENTION)` and `featureSet.supports(PreTradeFeature.WASH_TRADE_PREVENTION)` before invoking the corresponding step. v1 caches each as a `final boolean` set at `InstrumentProcessor` construction (catalog is restart-only). Disabled = silent skip per Rule R-06; no participant-visible reject. *Carried over from T-0038 deferred work.*
- [ ] Flip `PreTradeFeature.SELF_MATCH_PREVENTION` and `PreTradeFeature.WASH_TRADE_PREVENTION` from `Unimplemented("T-0027")` to `Implemented` once the matching-engine wiring lands; add both values to `application-features-full.yml`.

---

### T-0066 TrailingStop order type (`OrdType=6`)

id: T-0066
feature: none
component: C-MATCH, C-SESSION
tags: order-types, stop, trailing, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

`OrdType=6 (Stop Stop Loss / TrailingStop)` with `PegOffsetValue` (tag 211) and optionally `PegOffsetType` (tag 836). The stop trigger price tracks favourable market motion: for a sell stop, the trigger ratchets up as last-trade rises and stays put as it falls; mirror for buy. Once the unfavourable side moves through the trail, the stop triggers like a normal stop order.

**Open design questions** (an ADR is required before code):
- Re-evaluation cadence: every print (matches industry norm; cheap when batched) or every BBO change?
- Where does the trail offset live — `StopEntry` or a parallel `TrailingStopEntry`?
- Interaction with stop cascades (T-0007) — a triggered trail can fire another trail.

**Acceptance criteria**

- [ ] ADR: trail re-evaluation policy (per-fill vs per-BBO).
- [ ] `StopList`/`StopEntry` extended with `trailOffset` and `trailReferencePrice` fields.
- [ ] Per-fill listener (already used by F-022 fill audit) updates trail prices and re-tests trigger conditions.
- [ ] `FIXTranslator` parses `OrdType=6 + tag 211`; rejects without 211.
- [ ] `OrderTypeFeature.TRAILING_STOP` flipped to `Implemented`.
- [ ] Unit tests: trail ratchets correctly; triggers when unfavourable move passes the trail; correctly cascades to a regular stop on trigger.

**Origin:** carved out of T-0030.

---

### T-0067 Discretionary order type (tags 388 / 389)

id: T-0067
feature: none
component: C-MATCH, C-SESSION
tags: order-types, discretionary, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

A `DISCRETIONARY` order carries a visible limit price plus a hidden discretion offset (`DiscretionaryInstructions` 388, `DiscretionaryPrice` 389). The order may fill at any price within `[limit, limit ± discretionOffset]`, but only the limit shows in market data. The matching engine evaluates a wider acceptable-price range during sweep without changing how the order rests in the book.

**Open design questions** (ADR required):
- Does the discretion show on a fill-pair print, or is the fill price reported at the discretion price with the limit still resting at its original price?
- SMP / iceberg / AON interactions — discretion can change which orders match; does that change SMP key resolution?

**Acceptance criteria**

- [ ] ADR: visibility semantics + book-invariant statement (resting price = limit, discretion is private state).
- [ ] `MutableMatchingCommand` / SBE schema field for discretion offset (re-use a padding hole).
- [ ] `ClobMatchingEngine.sweepOppositeBook` allows fills against contra orders whose price is within `[limit, limit ± discretion]`.
- [ ] Resting-side: a contra aggressor that prices within a discretionary order's discretion range matches at the discretion's edge (canonical industry behaviour).
- [ ] `OrderTypeFeature.DISCRETIONARY` flipped to `Implemented`.
- [ ] Unit + system tests for the four combinations of {aggressor, resting} × {discretionary, non-discretionary}.

**Origin:** carved out of T-0030.

---

### T-0068 OneCancelsOther (`NewOrderList 35=E`) — design-first

id: T-0068
feature: F-? (new feature folder to be created in design phase)
component: C-SESSION
tags: order-types, oco, list-orders, fix
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

OCO is the smallest member of the `35=E NewOrderList` family — a list of two child orders linked by `ListID` (66); when one fills, the other cancels. The work introduces a whole new FIX message family to this codebase (parser, list-state machine, `ListStatus 35=N`, `ListStatusRequest 35=M`) and is the prerequisite for `Bracket` (T-0069).

**Design-first prerequisite** (per planning decision 2026-05-11): full requirements + design doc under `docs/system-design/features/NNN-list-orders/{requirements,design}.md` before any code. The design must cover at minimum: the 35=E parser surface, `ListExecutionInst (433)` semantics, the list-state machine (in-flight / one-filled / both-cancelled), cross-leg cancel orchestration on fill, and `ListStatus / ListStatusRequest` response model.

**Acceptance criteria**

- [ ] Requirements doc under `docs/system-design/features/NNN-list-orders/requirements.md` (covers OCO and Bracket).
- [ ] Design doc with the list-state machine, cross-leg orchestration, and FIX message sequence diagrams.
- [ ] Implementation: `35=E NewOrderList` parser; session-layer `OrderListStore`; on first child fill, dispatch Cancel for the sibling; emit `ListStatus 35=N` per state transition.
- [ ] `35=M ListStatusRequest` query support.
- [ ] `OrderTypeFeature.OCO` flipped to `Implemented`.
- [ ] Unit + system tests: two-leg OCO fills the first → second cancels; both fill rejected as race condition; both-leg cancel by participant.

**Origin:** carved out of T-0030. Largest piece; lands later in the T-0030 split sequence.

---

### T-0069 Bracket order (entry + OCO stop / take-profit)

id: T-0069
feature: F-? (shares the list-orders feature doc from T-0068)
component: C-SESSION
tags: order-types, bracket, list-orders, fix
blocked-by: [T-0068]
created: 2026-05-11
updated: 2026-05-11

Three-leg generalisation of OCO: an entry order (typically a limit), a protective stop, and a take-profit limit. The stop/take-profit pair forms an OCO that activates only after the entry fills. Implemented as an extension of the T-0068 list-state machine — same `35=E` message, three legs with `ListExecutionInst` discriminating the parent.

**Acceptance criteria**

- [ ] Design doc extension under `docs/system-design/features/NNN-list-orders/` covering the Bracket variant.
- [ ] Parent-fill triggers the OCO activation transition; sibling-fill on the OCO pair cancels the other child as in T-0068.
- [ ] `OrderTypeFeature.BRACKET` flipped to `Implemented`.
- [ ] Unit + system tests: entry fills → stop and take-profit become live; take-profit fills → stop cancelled; participant cancel of any leg before entry fill cancels the whole list.

**Origin:** carved out of T-0030.

---

### T-0070 Pegged-to-Primary (`PegPriceType=1`) — deferred until external SIP feed

id: T-0070
feature: none
component: C-SESSION, C-MATCH, C-MARKETDATA
tags: order-types, pegging, sip, deferred
blocked-by: []
created: 2026-05-11
updated: 2026-05-11

Pegs the order to the same-side BBO of the primary listing venue. Requires an external SIP (or vendor consolidated-tape) feed into the session/matching layers; that feed is **not currently part of the platform** and there is no funded effort to add one. This task is recorded as Planned so the catalog has a stable task ID to reference, but no work should be picked up here until the SIP-feed prerequisite is settled.

`PegTypeFeature.BID_ASK` remains `Unimplemented("T-0070")` while this task is dormant.

**Origin:** carved out of T-0030; explicitly out of scope per the original T-0030 BOARD entry ("spec stub only").

---

### T-0031 Cross orders (35=s) and multi-leg orders (35=AB)

id: T-0031
feature: none
component: C-SESSION, C-MATCH
tags: fix, block-trade, multi-leg
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Two complementary features that bring institutional / derivatives workflow to the venue:

**Cross orders (`NewOrderCross`, 35=s)**
A single member submits both sides of a trade for a pre-negotiated block. `CrossType` (tag 549) specifies behaviour:
- `1 = CrossAON`: both sides fill in full or both reject
- `2 = CrossIOC`: residual cancels
- `3 = CrossOneSide`: one side rests
- `4 = CrossSamePrice`: must execute at a single price, possibly subject to price-improvement window

Crosses have separate clearing and audit treatment — both sides are written as a single `TradeCaptureReport` with two `NoSides` entries already supported by `TradeCaptureReportBuilder`.

**Multi-leg orders (`NewOrderMultileg`, 35=AB)**
Used for option spreads, calendar spreads, futures spreads. Each leg has its own instrument, side, ratio (`LegRatioQty` tag 623). The strategy itself is an "instrument" in `SecurityDefinition` (35=c) — venues either:
- treat the spread as a single orderable book (separate `InstrumentProcessor` per spread) and leg out into the legs at fill time, or
- decompose into multiple linked single-leg orders that must fill atomically

**Design questions**
- Cross orders interact with price-band: a cross at a price far from market should be flagged or rejected — venues differ on policy
- Multi-leg "spread book" model: a calendar spread `BRN-Mar26 / BRN-Apr26` is a separate book; fills decompose into two single-leg trades. Where does the decomposition live?
- Multi-leg market-data: spread book has its own BBO; do we publish it on the existing `MarketDataFIXAcceptor` or a separate channel?
- `SecurityDefinitionRequest` (35=c) and `SecurityList` (35=y) become required for runtime spread instrument creation

- [ ] Requirements + design under `docs/system-design/features/NNN-cross-and-multileg/`
- [ ] Cross handler: 35=s parser; CrossType behaviour; both-sides single-trade emission
- [ ] Multi-leg: spread `Instrument` definition; new `MultilegProcessor` or generalised processor; leg-decomposition at fill
- [ ] `SecurityDefinitionRequest`/`SecurityDefinition` (35=c/d) for runtime spread creation
- [ ] System tests per cross type and at least one option-spread strategy

---

### T-0032 MassQuote and quote-management messages for market makers

id: T-0032
feature: F-011 (RFQ extension)
component: C-RFQ, C-SESSION
tags: fix, market-making, quote-management
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Beyond the per-RFQ workflow (already supported), market makers expect to submit two-sided quotes for many instruments in a single message and to receive structured acknowledgement.

**Scope**
- **MassQuote (35=i)** with `NoQuoteSets` and `NoQuoteEntries` repeating groups — one message can carry hundreds of instrument quotes; supersedes prior quotes from same `QuoteEntryID`.
- **QuoteAck (35=N) / QuoteStatusReport (35=AI)** — granular per-quote acceptance/rejection; rejected entries do not invalidate accepted ones in the same message.
- **QuoteStatusRequest (35=a)** — query state of an outstanding quote.
- **QuoteCancel (35=Z)** scope extension: cancel-all-quotes-for-session, cancel-by-quote-set, etc. (`QuoteCancelType` tag 298).

This is distinct from RFS streaming (T-0018): MassQuote is event-driven (refresh on demand) rather than a continuous stream.

**Design questions**
- MassQuote throughput: a market maker may refresh 1,000+ quotes per second; sequencer durability cost vs. ephemeral-quote model
- Storage: are mass quotes durable across reconnect? Most venues say no — quotes are tied to the session
- Interaction with CLOB: does a mass quote rest in the CLOB book like a limit order, or is it in a separate quote-only book the matching engine queries on incoming aggressive orders?

- [ ] Requirements + design — particularly the CLOB-integration model
- [ ] MassQuote translator + per-entry validator
- [ ] `QuoteStore` (per-session) with replace-on-quote-id semantics
- [ ] QuoteAck emission with per-entry status
- [ ] System test: 100-instrument mass quote → execute against one entry → remaining unaffected

---

### T-0033 Post-trade allocation, confirmation, and multi-leg trade capture

id: T-0033
feature: none
component: C-SESSION, C-AUDIT
tags: fix, post-trade, allocation, clearing
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Drop copy currently emits `TradeCaptureReport` (35=AE) per fill, but post-trade workflows (give-up, allocation to sub-accounts, clearing-firm assignment) are not modelled.

**Scope**
- **AllocationInstruction (35=J)** — submitted by the executing broker after a fill to break a block trade across multiple sub-accounts. Includes `NoAllocs` repeating group with `AllocAccount`, `AllocQty`, `AllocPrice`.
- **AllocationReport (35=AS)** — venue's response with status per allocation
- **AllocationInstructionAck (35=P)** — alternate ack flow
- **Confirmation (35=AK)** — final post-trade confirmation per allocation, including settlement instructions
- **ConfirmationAck (35=AU)** — counterparty ack

**TradeCaptureReport multi-leg extension**
- `NoLegs` (tag 555) repeating group on 35=AE — required for the multi-leg work in T-0031 and for option-spread fills

**Design questions**
- Where does allocation state live — extend `market-audit`, or a new `market-clearing` module?
- Allocation can occur intra-day or end-of-day — does the venue accept retroactive allocations after EOD?
- Settlement instructions: which subset of `SettlInstructions` (35=T) to support?

- [ ] Requirements + design + ADR
- [ ] 35=J/35=AS/35=AK message parsers and builders
- [ ] `AllocationStore` keyed by ExecID with status state machine
- [ ] Multi-leg `NoLegs` group on 35=AE
- [ ] System tests covering allocation submit → ack → confirmation cycle

---

### T-0034 Session-layer hardening — password expiry, TLS, FIXT.1.1, explicit gap recovery

id: T-0034
feature: none
component: C-SESSION
tags: fix, security, session-layer
blocked-by: []
created: 2026-05-02
updated: 2026-05-02

Session-level features that real venues require but are either delegated to QFJ defaults or absent.

**Scope**
- **Password expiry / change**: tags `553 NewPassword`, `554 Password`, `925 NewPasswordLength`. On Logon (35=A), if password is expired, reject with a specific tag-58 reason and require change. Member can change password by sending `NewPassword` on next Logon. Hash storage is required — current `PasswordAuthenticator` may already do this; verify and extend.
- **FIX/TLS**: enable TLS-wrapped sockets on the order-entry, market-data, and admin acceptors. EncryptMethod (tag 98) negotiation on Logon. Cipher suite policy.
- **FIXT.1.1 version negotiation**: many venues now require FIXT.1.1 + FIX 4.4 application-layer (tag 1128 `ApplVerID`). Allows clients to upgrade application versions without changing transport.
- **Explicit PossDup/PossResend handling**: the codebase relies entirely on QFJ FileStore for gap recovery. For circuit-breaker restart (where the file store may be wiped) a venue-level recovery story is needed: respond to ResendRequest (35=2) with explicit GapFill (35=4) for messages we cannot replay.
- **Multi-session per firm**: today supported per CompId; ensure mass-cancel and risk aggregation aggregate cleanly across multiple concurrent sessions for the same firm.

**Design questions**
- TLS: terminate at the application or in front (HAProxy/Envoy)? Latency cost vs. operational simplicity
- Password storage: BCrypt? Argon2? What rotation policy?
- ApplVerID: how do we want to evolve schema in future — is there a path to FIX 5.0 SP2 we should preserve?

- [ ] Requirements + design + ADR (likely two ADRs — security/TLS and session-layer)
- [ ] Password expiry on `PasswordAuthenticator`; force-change flow on Logon
- [ ] TLS-enabled QFJ acceptors; cert handling
- [ ] FIXT.1.1 negotiation
- [ ] Custom ResendRequest handler for unrecoverable gaps
- [ ] System tests for each concern

---

## Blocked

---

### T-0123 Migrate session layer (OE + Admin + DropCopy) to Artio + validate perf — umbrella

id: T-0123
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP
tags: artio, fix-engine, migration, session, order-entry, admin, dropcopy, ha-topology, performance, umbrella
blocked-by: [T-0128, T-0129, T-0130, T-0131]
created: 2026-05-21
updated: 2026-05-22

**Origin.** Phase 2 / step 1 of the QFJ → Artio migration per ADR-024 / ADR 032. Originally filed as a single ~12–16-session task; on 2026-05-22 the user authorised the split into five executable sub-tasks per CLAUDE.md §"No unilateral decomposition". T-0123 remains as the umbrella tracking the migration contract; closure happens mechanically when T-0131 (the final cleanup-and-gate sub-task) ticks every acceptance box below.

**Sub-task chain**

- T-0127 — TestKit spike + coexistence-shim design. (Planned.)
- T-0128 — Pure-data layer: `FIXTranslator`, outbound builders, SecurityStatus pair. (Blocked on T-0127.)
- T-0129 — All three acceptors + RFQ + lifecycle + FixTestClient rewire + 84 system tests. (Blocked on T-0128.)
- T-0130 — HA-topology warm-standby smoke test + sub-second RTO. (Blocked on T-0129.)
- T-0131 — Final perf gate + zero-QFJ scan + ADR sunset. (Blocked on T-0129, T-0130.) Closure of T-0131 closes this umbrella.

**Original scope (preserved as the contract the sub-task chain delivers)**

- Replace `MarketAcceptor` (OE) with Artio session acceptor + handler. → T-0129.
- Replace `AdminFIXHandler` with Artio's `MessageCracker` equivalent. → T-0129.
- Replace `DropCopyFIXAcceptor` with Artio acceptor. → T-0129.
- Replace `RfqResponsePoller` / RFQ-session wiring with Artio. → T-0129.
- Migrate `FIXTranslator`. → T-0128.
- Migrate `ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `KillSwitchNotifier`. → T-0128.
- Migrate `SecurityStatusBroadcaster` (T-0035) + `SecurityStatusRequestHandler` (35=e). → T-0128.
- Migrate `SessionRegistry`, `loggedInSessionIds()`, `onLogon`/`onLogout`, `ForceLogoutIoFilter` equivalent, `CancelOnDisconnectHandler`, recovery hooks, pending-cancel-all gating. → T-0129.
- Migrate `FixTestClient`. → T-0127 (spike) + T-0129 (rewire).
- Rewire the ~660 inbound tag-access sites. → T-0129.
- Rewire all 84 system tests. → T-0129.

**Acceptance (umbrella contract — every box owned by a sub-task; ticked when that sub-task closes)**

- [ ] Zero `quickfix.*` references in `market-session`, `market-admin`, `market-app`, `market-test-support`, `market-system-tests`. (Closes with T-0131.)
- [ ] All 84 system tests pass under Artio. (Closes with T-0129.)
- [ ] `BrokerPathLatencyIT` p99 inbound-to-outbound on the OE hot path improves or holds vs. the QFJ baseline (T-0037 numbers). (Closes with T-0131.)
- [ ] No regression on `HotPathAllocationProfilingIT`. (Closes with T-0131.)
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules. (Closes with T-0131.)
- [ ] `mvn test` green across all 18 modules. (Verified at T-0129 and again at T-0131.)
- [ ] **HA-topology smoke test**: warm-standby Artio engine consumes the matching event log + serves FIX subscribers with sub-second RTO under a primary kill. The load-bearing acceptance criterion that justified the migration; closure cannot land without it. (Closes with T-0130.)

**Out of scope**

- Removing QFJ from the dependency graph — T-0124 (chains off this umbrella unchanged).

**Estimate**

~12–16 sessions in total across T-0127 through T-0131; see each sub-task for the per-task budget.

**Risk**

`FixTestClient` rewire variance is now contained in T-0127's explicit risk-assessment session. If that session surfaces a >6-session test-support migration, a dedicated test-support sub-task gets filed before T-0129 starts (T-0127 ACs include filing that task if warranted).

**Related**

- T-0121 (Done): MD migration; Phase 2 PROCEED decision locked in via T-0126.
- T-0122 (Done): Phase 1 cleanup retired QFJ from `market-marketdata`.
- T-0124 (Blocked on T-0123): final dependency-removal cleanup; runs after this umbrella closes.
- ADR-024 / ADR 032: the migration's design records.
- T-0035 (Done 2026-05-21): SecurityStatus broadcaster + request handler — part of T-0128's surface.

---

### T-0128 Migrate FIXTranslator + outbound builders + SecurityStatus to Artio — umbrella

id: T-0128
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP
tags: artio, fix-engine, migration, session, codec, builders, security-status, t-0123-sub-2, umbrella
blocked-by: [T-0132, T-0133]
created: 2026-05-22
updated: 2026-05-24

**Origin.** Second sub-task of the T-0123 decomposition. Originally filed as a ~2–3-session task; on 2026-05-24 (T-0128 execution start) the scope was assessed as too large for one session (~2,646 LoC production + ~3,140 LoC test mirror across 6 classes) and the user authorised the split per CLAUDE.md §"No unilateral decomposition". T-0128 remains as the umbrella tracking the data-layer migration contract; closure happens mechanically when T-0132 + T-0133 close.

**Sub-task chain**

- T-0132 — ArtioFixTranslator sibling (the 1,618-LoC class + 7 mirror test files). Planned.
- T-0133 — Outbound builders + SecurityStatus pair (5 sibling classes + 5 mirror test files). Blocked on T-0132.

**Original scope (preserved as contract the sub-task chain delivers)**

- Migrate `FIXTranslator` (`35=D` / `F` / `G` / `H` / `q` / `AF` / `e`, 8 translate* methods covering OE + MassCancel + RFQ) → T-0132.
- Migrate `ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `KillSwitchNotifier` outbound encoders → T-0133.
- Migrate `SecurityStatusBroadcaster` (T-0035) builder side → T-0133.
- Migrate `SecurityStatusRequestHandler` (35=e dispatch) decoder side → T-0133.

**Acceptance (umbrella contract — every box owned by a sub-task; ticked when that sub-task closes)**

- [ ] All inbound translator unit tests pass against the Artio decoder. (Closes with T-0132.)
- [ ] Outbound builder unit tests pass against the Artio encoder. (Closes with T-0133.)
- [ ] `SecurityStatusBroadcaster` + `SecurityStatusRequestHandler` sibling unit tests green; behavioural parity vs T-0035 baseline. (Closes with T-0133.)
- [ ] No production wiring changes at acceptor / session level — QFJ remains the live ingress/egress. (T-0132 + T-0133.)
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules. (T-0132 + T-0133.)
- [ ] `mvn test` green across all 18 modules. (T-0132 + T-0133.)

**Out of scope**

- Acceptor migration — T-0129.
- System-test rewires — T-0129.
- Performance gates — T-0131.

**Estimate**

~4–6 sessions in total across T-0132 + T-0133 (refined upward from T-0128's original ~2–3 once the per-file LoC count was measured).

**Related**

- T-0123 (grand-umbrella, Blocked).
- T-0127 (Done): `test-support-coexistence.md` + `session-coexistence-shim.md` define the sibling-class pattern.
- T-0132 (Planned): ArtioFixTranslator.
- T-0133 (Blocked on T-0132): outbound builders + SecurityStatus pair.
- T-0129 (Blocked on this umbrella): acceptor migration that wires the sibling classes into production.
- T-0035 (Done): SecurityStatus broadcaster — origin of the broadcaster + request-handler surface.

---

### T-0133 Add Artio outbound builders + SecurityStatus sibling classes

id: T-0133
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP
tags: artio, fix-engine, migration, session, builders, security-status, t-0128-sub-2, t-0123-sub-2
blocked-by: [T-0132]
created: 2026-05-24
updated: 2026-05-24

**Origin.** Second sub-task of the T-0128 decomposition (filed 2026-05-24). Mirrors the outbound encoder + SecurityStatus surface (1,028 LoC production + 990 LoC tests across 5 classes) — the rest of T-0128's original scope, less the `FIXTranslator` which T-0132 handles separately.

**Scope**

- Add `ArtioExecutionReportBuilder` (mirror of `ExecutionReportBuilder`, 513 LoC) — Artio `ExecutionReportEncoder` model; same builder methods (`buildAck`, `buildFill`, `buildCancelAck`, `buildCancelReject`, `buildReplaceAck`, `buildReplaceReject`, …).
- Add `ArtioTradeCaptureReportBuilder` (mirror of `TradeCaptureReportBuilder`, 120 LoC) — Artio `TradeCaptureReportEncoder`.
- Add `ArtioKillSwitchNotifier` (mirror of `KillSwitchNotifier`, 69 LoC) — Artio session-side notification path.
- Add `ArtioSecurityStatusBroadcaster` (mirror of `SecurityStatusBroadcaster`, 222 LoC) — builder side moves; the push-to-all-logged-in-sessions iteration stays on QFJ via the coexistence shim until T-0129.
- Add `ArtioSecurityStatusRequestHandler` (mirror of `SecurityStatusRequestHandler`, 104 LoC) — decoder side moves; dispatch wiring stays on QFJ.
- Add mirror test classes:
  - `ArtioExecutionReportBuilderTest` (~526 LoC).
  - `ArtioTradeCaptureReportBuilderTest` (~139 LoC).
  - `ArtioKillSwitchNotifierTest` (~49 LoC).
  - `ArtioSecurityStatusBroadcasterTest` (~198 LoC).
  - `ArtioSecurityStatusRequestHandlerTest` (~128 LoC).

**Acceptance**

- [ ] Five Artio sibling production classes ship; same package, same javadoc style; no Spring annotations.
- [ ] Five mirror test classes ship and pass; each scenario in the QFJ-side test has a matching scenario in the Artio-side test.
- [ ] `ArtioSecurityStatusBroadcaster` + `ArtioSecurityStatusRequestHandler` test scenarios cover the T-0035 baseline (full FIX 326 vocabulary, halt-reason routing, feature-catalog gate, snapshot 35=W MDEntryType='f' appending).
- [ ] No production wiring changes — QFJ remains the live outbound path.
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.

**Out of scope**

- ArtioFixTranslator — T-0132.
- Acceptor wiring — T-0129.

**Estimate**

~2–3 sessions.

**Related**

- T-0128 (umbrella, Blocked on T-0132 + this).
- T-0123 (grand-umbrella).
- T-0127 (Done): `session-coexistence-shim.md` defines the sibling-class pattern.
- T-0132 (Blocked → unblocks this): ArtioFixTranslator sibling.
- T-0035 (Done): SecurityStatus broadcaster — origin of the surface migrated here.

---

### T-0129 Migrate session acceptors (OE + Admin + DropCopy + RFQ) + lifecycle + FixTestClient + 84 system tests

id: T-0129
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP, C-TEST
tags: artio, fix-engine, migration, session, order-entry, admin, dropcopy, rfq, lifecycle, test-support, system-tests, t-0123-sub-3
blocked-by: [T-0128]
created: 2026-05-22
updated: 2026-05-22

**Origin.** Third sub-task of the T-0123 decomposition. The big-bang per-layer acceptor switch per ADR-024 §"Why big-bang, not gradual" — all three acceptors (OE / Admin / DropCopy) migrate together. RFQ session wiring + lifecycle + test-support rewire ship in the same task because they share the underlying `FixLibrary` / `SessionRegistry` surface; splitting them would extend the coexistence-shim lifetime and trade one big task for two-and-a-half.

**Scope**

- Replace `MarketAcceptor` (OE) with Artio session acceptor + handler. Inbound `35=D`/`F`/`G`/`H`/`q`/`AF` dispatch routes via the T-0128-migrated `FIXTranslator`.
- Replace `AdminFIXHandler` with Artio's `MessageCracker` equivalent.
- Replace `DropCopyFIXAcceptor` with Artio acceptor; trade fan-out (`35=8` Trade → DC `35=AE`) flows through the Artio session-write API.
- Replace `RfqResponsePoller` / RFQ-session wiring with Artio; quote-collection + selection + anonymisation paths re-target.
- Migrate `SessionRegistry`, `MarketAcceptor.loggedInSessionIds()`, `onLogon`/`onLogout` lifecycle, `ForceLogoutIoFilter` equivalent (Artio), `CancelOnDisconnectHandler`, recovery hooks, pending-cancel-all gating.
- Rewire the ~660 inbound tag-access sites from `quickfix.Message.getField` to Artio decoder accessors. (Per ADR-024 inventory.)
- Migrate `FixTestClient` (test-support) per the T-0127 design.
- Rewire all 84 system tests; chase regressions.
- Retire the coexistence shim landed in T-0127 — the system is single-engine (Artio) at the session layer when this task closes.
- Swap production wiring so the T-0128 builders + translator are the live path; QFJ acceptors and their helpers go to deletion candidates (final deletion sweep in T-0131).

**Acceptance**

- [ ] All 84 system tests pass under Artio.
- [ ] `MarketAcceptor`, `AdminFIXHandler`, `DropCopyFIXAcceptor`, `RfqResponsePoller`, `SessionRegistry`, `ForceLogoutIoFilter`, `CancelOnDisconnectHandler`, `FixTestClient` — all using Artio APIs in production wiring; QFJ-side classes either deleted or marked for deletion in T-0131.
- [ ] Coexistence shim retired (per the T-0127 design's exit criteria).
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.

**Out of scope**

- HA-topology smoke test — T-0130.
- Performance gates (`BrokerPathLatencyIT`, `HotPathAllocationProfilingIT`) — T-0131.
- Zero-QFJ-reference scan across all 5 modules + dependency removal — T-0131 / T-0124.

**Estimate**

~6–8 sessions. Largest sub-task; test churn dominates (half the budget is the 84-system-test rewire + regression chase, half is production-code work). If the regression chase blows budget, file a follow-up "system-test fix-up" task before declaring closure — do NOT mark this task done with mixed-state acceptance boxes (CLAUDE.md §"No unilateral decomposition").

**Related**

- T-0123 (umbrella).
- T-0127 (Done): coexistence-shim design that lets this task land.
- T-0128 (Done): pure-data layer this task wires into production.
- T-0130 (Blocked on this): HA-topology smoke test.
- T-0131 (Blocked on this): final perf + cleanup gate.

---

### T-0130 HA-topology warm-standby Artio smoke test + sub-second RTO

id: T-0130
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP, C-TEST
tags: artio, fix-engine, migration, session, ha-topology, warm-standby, rto, smoke-test, t-0123-sub-4
blocked-by: [T-0129]
created: 2026-05-22
updated: 2026-05-22

**Origin.** Fourth sub-task of the T-0123 decomposition. The load-bearing AC-7 from the original T-0123: "warm-standby Artio engine consumes the matching event log + serves FIX subscribers with sub-second RTO under a primary kill." ADR-024's HA-topology re-open trigger has no QFJ-only solution, so closure of the umbrella cannot land without it.

**Scope**

- Stand up a warm-standby Artio session acceptor process that subscribes to the matching event log (Aeron Archive per ADR 032 Q2 — defer-to-T-0123 decision is now this task) and pre-builds its session state from the live FIX session sequence numbers.
- Implement the Library/Engine virtual-IP handoff per ADR 032 Q3 — when the primary's lease expires, the standby promotes, takes over the FIX listening socket(s), and resumes serving subscribers under the same FIX session identities.
- New `SessionLayerWarmStandbyRtoIT` (in `market-system-tests` or `market-container-tests`, whichever fits the existing failover-test pattern) — boots primary + standby, drives steady-state OE traffic at ~50/s, kills primary, measures wall-clock RTO from kill → standby accepting first new sequence number.
- Document the operational topology in `docs/system-design/system/artio-migration.md` (or a new HA-specific addendum).

**Acceptance**

- [ ] `SessionLayerWarmStandbyRtoIT` measures sub-second RTO across a representative scenario set (clean kill, kill mid-batch, kill during snapshot).
- [ ] HA-topology design doc updated with the warm-standby operational picture.
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green.
- [ ] `mvn test` green across all 18 modules.

**Out of scope**

- Performance gates on the hot path — T-0131.
- Zero-QFJ scan + ADR sunset — T-0131 / T-0124.
- F-036-style orchestrator-driven failover (different test surface) — T-0076 / T-0092.

**Estimate**

~2–3 sessions.

**Related**

- T-0123 (umbrella).
- T-0129 (Blocked → unblocks this): the production-side session migration this test exercises.
- T-0131 (Blocked on this): final perf + cleanup gate.
- T-0076: matching-layer RTO measurement (different layer, different blast radius).
- ADR 032 Q3: Library/Engine handoff design this task implements.

---

### T-0131 Session-layer Artio migration — final perf gate + zero-QFJ scan + ADR sunset

id: T-0131
feature: none (cross-cutting infrastructure)
component: C-SESSION, C-APP, C-TEST
tags: artio, fix-engine, migration, session, performance, cleanup, gate, adr-024, t-0123-sub-5
blocked-by: [T-0129, T-0130]
created: 2026-05-22
updated: 2026-05-22

**Origin.** Fifth and final sub-task of the T-0123 decomposition. Closes the migration contract: performance gates, the zero-QFJ scan across all five session-layer modules, and the ADR sunset. Closure of this task mechanically closes the T-0123 umbrella; T-0124 (QFJ dependency removal) then unblocks.

**Scope**

- Run `BrokerPathLatencyIT` against the Artio-migrated OE hot path; verify p99 inbound-to-outbound improves or holds vs. T-0037 QFJ baseline. If regression, stop-and-report (do not mark this gate green silently).
- Run `HotPathAllocationProfilingIT`; verify no allocation regression.
- Final QFJ deletion sweep: any classes / fields / config keys marked for deletion in T-0129's "deletion candidates" list get deleted here. `grep -r "quickfix" market-{session,admin,app,test-support,system-tests}/src` returns no matches.
- Mark ADR-024 as superseded by ADR 032, pointing at this task as the closure record. (Distinct from T-0124's pom-level sunset.)
- Full reactor `mvn install` + `mvn test` green across all 18 modules.

**Acceptance**

- [ ] `BrokerPathLatencyIT` p99 OE hot path improves or holds vs T-0037 QFJ baseline.
- [ ] `HotPathAllocationProfilingIT` no regression.
- [ ] Zero `quickfix.*` references in `market-session`, `market-admin`, `market-app`, `market-test-support`, `market-system-tests`.
- [ ] ADR-024 marked superseded (in-content; pom-level QFJ removal happens in T-0124).
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.
- [ ] T-0123 umbrella's seven acceptance boxes all ticked via the sub-task chain.

**Out of scope**

- Removing the QFJ jars from `pom.xml` — T-0124.
- Test-support cleanup beyond `market-test-support/src` — already inside the zero-scan.

**Estimate**

~1–2 sessions.

**Related**

- T-0123 (umbrella) — closure of this task triggers umbrella closure.
- T-0124 (Blocked on T-0123) — runs after this; finalises the dependency graph.
- T-0037: original QFJ-baseline latency numbers this gate compares against.
- ADR-024 / ADR 032.

---

### T-0124 Drop QFJ dependency + final cleanup

id: T-0124
feature: none (cross-cutting infrastructure)
component: C-APP, C-MARKETDATA, C-SESSION, C-TEST
tags: artio, fix-engine, migration, cleanup, dependency-management, post-t-0123
blocked-by: [T-0123]
created: 2026-05-21
updated: 2026-05-21

**Origin.** Phase 2 / step 2. After T-0123 closes (no QFJ references anywhere on the source surface), drop the QFJ dependency from `pom.xml` and finalise the migration record.

**Scope**

- Remove `org.quickfixj:quickfixj-core`, `quickfixj-messages-fix44`, etc. from `pom.xml` dependency management.
- Delete any remaining test-support / system-test code that imported QFJ (last sweep after T-0123's primary rewire).
- Update `docs/tech-design/reference/dependency-management.md` — QFJ row removed; Artio + Aeron rows reflect the live stack.
- Sunset ADR-024 (mark "Superseded by" the migration ADR from T-0119).

**Acceptance**

- [ ] `grep -r "quickfix" market-*/src` returns no matches.
- [ ] `quickfixj` jars no longer in `mvn dependency:tree`.
- [ ] All 18 modules build green; full reactor + perf-IT triad green.
- [ ] ADR-024 marked superseded; migration ADR cross-references it.

**Out of scope**

- None — this is the final task in the migration sequence.

**Estimate**

~1 session.

**Related**

- T-0123 (Blocked): the migration this cleanup follows.
- ADR-024: the parking memo being formally retired by this task.

---

### T-0092 F-036 orchestrator system tests — matching-side migration impls + remaining topology / RTO / chaos coverage

id: T-0092
feature: F-036
component: C-MATCH, C-APP, C-TEST
tags: orchestrator, system-tests, migration, failover-rto, topology-c, topology-d, rolling-deploy, chaos, aeron, cross-host-transport, f036-systest
blocked-by: [T-0091]
created: 2026-05-14
updated: 2026-05-14

Completes orchestrator system-test coverage after T-0091's smoke proves the spawn harness works. Lands the matching-side hooks needed for live-migration tests, the cross-host (Aeron) variants of the cross-process transports landed for Topology B in T-0091, and the higher-scenario system tests across topologies, failover RTO, rolling deploy, and chaos scenarios.

**Why blocked on T-0091**: every test below depends on the coordinator entry point + agent + manifest spawn machinery that T-0091 lands, plus the role-per-JVM transport pattern (matching channel + admin broadcast over Chronicle Queue) that Phase B/C of T-0091 establishes. T-0092 extends that pattern to cross-host topologies.

**In scope**

1. **`market-matching` migration hooks** — real implementations of the two `market-api` interfaces:
   - `BookSnapshotProvider` — snapshot a live `OrderBook`'s open orders + stop list under a quiesce point; emit the snapshot via the orchestrator's migration channel
   - `InstrumentEventStream` — tap the per-instrument outbound queue so the standby can subscribe and catch up live events during `CATCH_UP` / `SYNC` phases
   - Both must integrate without violating the allocation-free hot-path constraint — snapshot/event emission happens off the matching thread
2. **Cross-host (Aeron) variants of the per-role cross-process transports landed in T-0091** — for Topology C / D the on-host filesystem of Chronicle Queue is not available; each cross-process transport needs an Aeron-backed sibling impl following the existing `MarketDataRelayAeronConfiguration` pattern. Specifically:
   - **Matching channel over Aeron**: `MatchingTransportConfiguration` gains a third `type` value (`AERON`) producing an Aeron-backed `Transport<MatchingCommand, MatchingEvent>`. `SessionTransportConfiguration` likewise. The session JVM publishes commands over an Aeron publication, the matching JVM subscribes; events flow in reverse. Bean wiring shape unchanged — only the impl chosen via `market.transport.matching-channel.type=AERON`.
   - **Admin broadcast over Aeron**: same pattern — `AdminBroadcastConfiguration` (landing in T-0091's Phase C) gains an `AERON` mode. The admin-active JVM publishes admin commands; session/matching/market-data role JVMs subscribe to apply them locally. Aeron MDC for fan-out.
   - **`ManifestHostResolver` plumbing**: per-host launch commands receive `-Dmarket.transport.*.type=AERON` + Aeron channel URI (e.g. `aeron:udp?endpoint=...`) rather than `chronicle-path`. Per-shard channel allocation derived from manifest host inventory.
3. **Topology C system test** — two simulated hosts (separate port ranges, separate Aeron channel URIs), full orchestrator-driven deploy with the AERON-mode transports, FIX order round-trip
4. **Topology D system test** — three simulated hosts, exercises the cold-spare session bind path landed in Phase 7 (T-0089); validates `market.session.mode = COLD_SPARE` + `SessionColdSpareController` watching the binding key (the `market-session` impl of that spec is a precondition — track it as a sibling task if not yet landed)
5. **`RollingDeploySystemTest`** — drives a rolling deploy of the matching role under a continuous order-submission driver; asserts zero rejected orders end-to-end
6. **`FailoverRtoSystemTest`** — kills the matching primary mid-flight; measures wall-clock RTO from kill → standby accepting first new seq-num; ties into T-0076's RTO SLO
7. **`MigrationDuringTradingSystemTest`** — migrates an instrument from one matching process to another while a driver submits at ~200 orders/sec; asserts zero lost orders, monotonic seq-nums, no duplicate fills
8. **`ChaosScenariosNightlyTest`** — the multi-host failure scenarios from F-036 requirements.md ("Multi-host failure scenarios" section); nightly schedule (excluded from default `mvn test`)

**Acceptance criteria**

- [ ] `market-matching` exposes `BookSnapshotProvider` + `InstrumentEventStream` impls; allocation-free hot-path constraint verified by JCStress/manual review (no per-event heap allocations on the matching thread)
- [ ] Matching channel `AERON` transport mode wired in `MatchingTransportConfiguration` + `SessionTransportConfiguration`; bean-wiring contract identical to `CHRONICLE`/`IN_PROCESS`, swap is a config-property change
- [ ] Admin broadcast `AERON` mode wired (same pattern, mirrors `MarketDataRelayAeronConfiguration` reference impl)
- [ ] `ManifestHostResolver` synthesizes per-role launch commands with Aeron channel URIs for Topology C+; matching+session+admin agree on the URI for the same shard/deployment
- [ ] `TopologyCSystemTest` passes end-to-end (real Aeron MDC between two simulated hosts)
- [ ] `TopologyDSystemTest` passes end-to-end (precondition: `market.session.mode = COLD_SPARE` + `SessionColdSpareController` landed in `market-session`; open a sibling task if not)
- [ ] `RollingDeploySystemTest` passes with zero rejected orders measured at the FIX wire
- [ ] `FailoverRtoSystemTest` measures + asserts RTO under the SLO from T-0076
- [ ] `MigrationDuringTradingSystemTest` passes at 200 orders/sec; per-instrument invariants (monotonic seq, no dup fills, no lost orders) verified
- [ ] `ChaosScenariosNightlyTest` lands as `@Tag("nightly")` and is excluded from default surefire run

**Out of scope** (open as separate tasks if/when needed):
- mTLS auth between CLI/coordinator/agent
- Realistic dashboard JSON for B/C/D/E + Loki forwarding (operational artefacts, not test coverage)
- Operational runbooks
- Network-partition simulations under emulated jitter / link loss (needs IT infrastructure beyond per-fork process spawning)

**Relates to:** T-0091 (blocker — coordinator entry point + Topology B smoke), T-0089 (Topology D session bind path), T-0076 (failover RTO SLO), T-0017 (sparse instrument universe — distinct workstream, not blocking)

**Origin:** session 2026-05-14 — follow-on to T-0091 capturing the remaining F-036 system-test surface in one task; can be sliced into per-test tasks if execution prefers smaller chunks.

---

### T-0078 Measure production-hardware SLOs — deferred until production hardware is available

id: T-0078
feature: none
component: C-MATCH, C-SESSION, C-MARKETDATA, C-RFQ, C-AUDIT, C-ADMIN, C-TEST
tags: performance, slo, latency, measurement, production-hardware, deferred
blocked-by: []
created: 2026-05-12
updated: 2026-05-12

Run every dev-hardware measurement from T-0071..T-0077 against a production-class environment per `benchmark-spec.md` (x86-64 ≥ 4 dedicated cores, DDR4-3200, NVMe SSD, Linux ≥ 5.15, `tcp_nodelay`, CPU affinity / `isolcpus` / `nohz_full`, kernel tuned for low-jitter, 10 GbE or better, ZGC + `AlwaysPreTouch`). Populate the production-hardware columns in `performance-targets.md §9` and validate the production-tier SLOs.

**Why this task is in Blocked rather than Planned**

No production-class hardware is currently available to the project. The dev-hardware measurements (T-0071..T-0077) characterise what `SustainedThroughputIT` and CI runs measure; they do **not** validate the production-tier SLOs in `performance-targets.md`. Closing that gap requires a real, kernel-tuned Linux host.

**Implicit dependency** — this task isn't blocked on any other task; it's blocked on the **availability of production hardware**. Listed under Blocked rather than Planned to make that distinction explicit. When hardware becomes available, move to Planned and pick up after T-0071..T-0077 have characterised the dev baseline (so the prod numbers are interpretable as a delta from a known dev environment).

**Acceptance criteria**

- [ ] Production environment provisioned and documented (kernel version, CPU affinity, GC config, network setup).
- [ ] Each of T-0071..T-0077's measurement scenarios re-run on the production environment.
- [ ] `performance-targets.md §9` table populated with production-hardware numbers alongside the existing dev-hardware numbers.
- [ ] Any production SLO not met logged with a one-line root-cause analysis (most likely candidates: NUMA effects under load, network-card driver tuning, Aeron Media Driver placement in Topology B/C).
- [ ] Production-hardware multiplier vs. dev (the "5–10×" claim in §2) validated or revised in `performance-targets.md §2`.

**Origin:** dev-hardware measurement campaign against `performance-targets.md` SLOs (T-0071..T-0077) characterises only one of the two hardware baselines documented in the doc. This task closes the other half when the prerequisite hardware exists.

---

## Done

Completed tasks are archived in [`BOARD-DONE.md`](BOARD-DONE.md). When a task in `## In Progress` is completed, **append** the block at the top of `BOARD-DONE.md`'s `## Done` section (so the newest completion is first), tick its acceptance criteria, and remove it from this file.

The split keeps the active board (Planned / In Progress / Blocked) at a manageable length; the historical record lives alongside.

