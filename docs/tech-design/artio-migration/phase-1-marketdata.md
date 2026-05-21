# T-0121 — Market-data layer migration + perf validation

**Goal:** replace QFJ in `market-marketdata` with Artio; validate the perf claim that justifies the entire migration.

**Closure gate:** `MarketDataLatencyIT.md.snapshot-rtt` **p99 ≤ 1.0 ms** (stretch goal **p99 ≤ 200 µs** — the binary-venue anchor). If the bar is missed, **stop and report** before declaring T-0121 closed.

## Files to delete

| Path | Reason |
|---|---|
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/PreEncodedRawIncrementalRefreshMessage.java` | QFJ-bypass hack; Artio writes raw bytes natively |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/PreEncodedRawSnapshotMessage.java` | Same |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/PreEncodedRawSecurityStatusMessage.java` | Same |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/PreEncodedRawTradingSessionStatusMessage.java` | Same |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/PreEncodedRawBodyAssembler.java` | Only consumer was the four `PreEncodedRaw*Message` classes |
| `market-marketdata/src/test/java/com/soliscode/market/marketdata/fixmd/plugins/fix44standard/Fix44StandardPluginWireParityTest.java` | Per ADR 032 Q4; strangler-fig artifact, retires |

## Files to rewrite (QFJ ⇒ Artio)

| Path | Change |
|---|---|
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/MarketDataFIXAcceptor.java` | QFJ `Application` ⇒ Artio `SessionHandler` + acceptor wiring |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/MdFixWriter.java` | QFJ `Session.sendToTarget` ⇒ Artio `Session.trySend(DirectBuffer, ...)` |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/MdFixWriterPool.java` | Per-session writer model — Artio's session-library model |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/MdFixAcceptorBridge.java` | Session-callback wiring (`onSubscribe` / `onUnsubscribe` / `onSessionDisconnect`) to Artio session events |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/SafePluginProxy.java` | `Session` arg now Artio's — the proxy is engine-aware only at the call surface |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/MdFixSubscriber.java` | Subscribe-time `Session` lookup against Artio's session registry |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/SessionDialectResolver.java` | No QFJ touchpoints today — should be a no-op rewire |

## Files to edit (SPI simplification per ADR 032 appendix)

| Path | Change |
|---|---|
| `market-api/src/main/java/com/soliscode/market/api/fixmd/spi/MdFixFormatPlugin.java` | Remove `frameForSession` method — Artio owns framing |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/plugins/fix44standard/Fix44StandardPlugin.java` | Drop `frameForSession` implementation |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/SafePluginProxy.java` | Drop `frameForSession` proxy method |
| `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/FrameSlot.java` | No change to MSG_TYPE constants; the routing in MdFixWriter switches from QFJ `PreEncodedRaw*Message` to Artio direct `DirectBuffer` writes |

## Files to migrate in test-support

| Path | Change |
|---|---|
| `market-test-support/src/main/java/com/soliscode/market/test/marketdata/MarketDataTestClient.java` | QFJ `SocketInitiator` ⇒ Artio `LibraryConfiguration` initiator |

## Tests to keep (rewire only)

All `market-marketdata` unit tests pass through the migrated code unchanged at the assertion level. Setup/fixture code that constructs QFJ messages migrates to Artio equivalents. Affected tests (approximate count from the F-038 surface):
- `Fix44StandardPluginTest` (~14 tests)
- `Fix44StandardPluginSpliceOffsetTest` (~12 tests)
- `MdFixEventDispatcherTest` (~15 tests)
- `MdFixAcceptorBridgeTest` (~18 tests after T-0117's additions)
- `MdFixSubscriptionRegistryTest`
- `MdFixWriterTest`
- `MdFixWriterPoolTest`
- `SafePluginProxyTest`
- `MdFixPluginRegistryTest`
- `ChronicleRelayTopologyIntegrationTest` (4 tests after T-0117's additions)

## Tests to add

| Path | Purpose |
|---|---|
| `market-marketdata/src/test/java/com/soliscode/market/marketdata/fixmd/ArtioPluginInboundOtfTest.java` | Validate `parseDialectMdReqExtensions` works over Artio's `DirectBuffer` slice — the OTF inbound pattern from ADR 032 appendix. **Validates the external-plugin claim before T-0123 starts.** |
| `market-marketdata/src/test/java/com/soliscode/market/marketdata/fixmd/ArtioQfjFieldParityTest.java` | Side-by-side field-by-field comparison: QFJ-emitted vs. Artio-emitted `35=W` / `35=X` / `35=f` / `35=h`. Drives off the same fixture data. |

## Perf-IT acceptance bars

| IT | Bar (T-0121 close) |
|---|---|
| `MarketDataLatencyIT.md.snapshot-rtt` p99 | ≤ **1.0 ms** (mandatory); ≤ **200 µs** (stretch — binary-venue anchor) |
| `MarketDataLatencyIT.md.snapshot-rtt` p50 | ≤ **500 µs** |
| `MarketDataLatencyIT.md.subscribe-to-first` p99 | ≤ **1.0 ms** |
| `HotPathAllocationProfilingIT.MatchingThreadHotPath.fanOut*` | gc.alloc.rate.norm < 1.0 B/op (unchanged) |
| `BrokerPathLatencyIT` | No regression vs. baseline |

The T-0115 acceptance bar was `p99 ≤ 1.0 ms` for QFJ-shave; Artio should clear it natively without any per-shave work.

## Dual-engine validation during the migration window

During the window between T-0121 close and T-0123 close:
- QFJ session-layer (OE + Admin + DropCopy) on current ports.
- Artio MD-layer on the MD port.
- One Aeron Media Driver; one Artio engine with MD session config only.
- Both engines share `MdFixSubscriptionRegistry` / `DepthCacheStore` for the dual-engine field-parity test.

The window length is bounded by T-0123's close date — see [phase-2-session.md](phase-2-session.md).

## Acceptance checklist

- [ ] Zero `quickfix.*` references in `market-marketdata/src/main`.
- [ ] All `market-marketdata` unit tests pass.
- [ ] `ChronicleRelayTopologyIntegrationTest` passes (primary→relay→standby→FIX wire for `35=W`/`X`/`f`/`h`).
- [ ] `MarketDataLatencyIT` p99 / p50 acceptance bars (above) met.
- [ ] `HotPathAllocationProfilingIT` < 1.0 B/op preserved.
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.
- [ ] Dual-engine integration smoke test: a QFJ session-layer logon and an Artio MD-layer logon coexist in the same JVM without interference.
- [ ] `ArtioPluginInboundOtfTest` validates the external-plugin OTF inbound path empirically.

## Stop-and-report condition

If the p99 acceptance bar is not met by the end of the migration, **stop and report** before declaring T-0121 closed. The perf claim is the entire justification for Phase 2.
