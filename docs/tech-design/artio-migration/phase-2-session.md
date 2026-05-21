# T-0123 — Session layer migration (OE + Admin + DropCopy) + HA-topology smoke test

**Goal:** replace QFJ in the session, admin, and drop-copy layers — the entire remaining QFJ surface — and validate the warm-standby capability that activated this migration.

**Closure gate:** zero `quickfix.*` references in `market-session` / `market-admin` / `market-app` / `market-test-support` / `market-system-tests`; all 115 system tests pass under Artio; HA-topology smoke test passes (sub-second RTO, no participant reconnect).

## Why all three together

Per ADR 024 §"Why big-bang, not gradual" — strategic substitution ("only migrate OE and MD; leave QFJ for Admin / DC") trades a clear-cut migration for permanent dual-engine operation. Admin's `AdminFIXHandler` is one `MessageCracker`; DropCopy is one acceptor. Splitting them out preserves the dual-engine problem after Phase 2 lands.

## Files to delete

| Path | Reason |
|---|---|
| Existing QFJ-side `SessionSettings` / `SessionFactory` wiring in `market-app/src/main/java/com/soliscode/market/app/config/SessionConfiguration.java` | Replaced by Artio engine FIX-session configs |
| Any `quickfix.fix44.*` message-builder helpers not already covered by `ExecutionReportBuilder` / `TradeCaptureReportBuilder` | Subsumed by Artio's typed encoders |
| `FixTestClient` QFJ-side initiator scaffolding | Replaced by Artio TestKit initiator |

## Files to rewrite

### `market-session`

| Path | Change |
|---|---|
| `market-session/src/main/java/com/soliscode/market/session/MarketAcceptor.java` | QFJ `Application` ⇒ Artio session handler |
| `market-session/src/main/java/com/soliscode/market/session/SessionHandler.java` | Inbound message dispatch via Artio decoders |
| `market-session/src/main/java/com/soliscode/market/session/FIXTranslator.java` | All `getString` / `getInt` / `getChar` / `getDouble` / `getDecimal` over the ~293 tag-access sites |
| `market-session/src/main/java/com/soliscode/market/session/ExecutionReportBuilder.java` | QFJ `quickfix.fix44.ExecutionReport` ⇒ Artio FIX 4.4 `ExecutionReport` encoder |
| `market-session/src/main/java/com/soliscode/market/session/TradeCaptureReportBuilder.java` | Same shape; FIX 4.4 `TradeCaptureReport` encoder |
| `market-session/src/main/java/com/soliscode/market/session/KillSwitchNotifier.java` | QFJ `Session.sendToTarget` ⇒ Artio `Session.trySend` |
| `market-session/src/main/java/com/soliscode/market/session/SecurityStatusBroadcaster.java` | T-0035 work — `Session.sendToTarget` ⇒ Artio |
| `market-session/src/main/java/com/soliscode/market/session/SecurityStatusRequestHandler.java` | T-0035 work — inbound `35=e` parsing via Artio |
| `market-session/src/main/java/com/soliscode/market/session/CancelOnDisconnectHandler.java` | Session-disconnect callback wiring |
| `market-session/src/main/java/com/soliscode/market/session/DropCopyFIXAcceptor.java` | QFJ `Application` ⇒ Artio session handler |
| `market-session/src/main/java/com/soliscode/market/session/ForceLogoutIoFilter.java` | QFJ MINA filter ⇒ Artio equivalent (or delete if Artio's session-management API obviates it) |
| `market-session/src/main/java/com/soliscode/market/session/RfqResponsePoller.java` | Outbound dispatch via Artio |

### `market-admin`

| Path | Change |
|---|---|
| `market-admin/src/main/java/com/soliscode/market/admin/fix/AdminFIXHandler.java` | QFJ `MessageCracker` ⇒ Artio session handler |
| `market-admin/src/main/java/com/soliscode/market/admin/fix/AdminFIXTranslator.java` | Tag-access rewire |

### `market-app`

| Path | Change |
|---|---|
| `market-app/src/main/java/com/soliscode/market/app/config/SessionConfiguration.java` | Three new Artio FIX-session config entries (OE on port 9100, Admin on 9400, DropCopy on 9300); QFJ `SocketAcceptor` wiring deletes |
| `market-app/src/main/java/com/soliscode/market/app/config/ArtioInfrastructureConfiguration.java` | Engine config extends from T-0120/T-0121 with the three new sessions |
| `market-app/src/main/resources/application.yml` | `market.artio.engine.*` adds the three new port + SenderCompID entries |
| `market-app/src/main/java/com/soliscode/market/app/config/SecurityConfiguration.java` | Artio session-acquire authorization (replaces QFJ `Acceptor` certificate validation hooks) |

### `market-test-support`

| Path | Change |
|---|---|
| `market-test-support/src/main/java/com/soliscode/market/test/fix/FixTestClient.java` | QFJ `SocketInitiator` ⇒ Artio TestKit initiator. **The largest single block of this task.** Preserves `awaitExecReport` / `awaitMessage` / `clearCaptured` / `capturedMessages` API so the ~115 dependent system tests don't need to change |
| `market-test-support/src/main/java/com/soliscode/market/test/fix/builder/NewOrderSingleBuilder.java` | Build Artio FIX 4.4 `NewOrderSingle` instead of QFJ |
| `market-test-support/src/main/java/com/soliscode/market/test/fix/builder/OrderCancelRequestBuilder.java` | Same |
| `market-test-support/src/main/java/com/soliscode/market/test/fix/builder/OrderCancelReplaceRequestBuilder.java` | Same |
| `market-test-support/src/main/java/com/soliscode/market/test/fix/builder/OrderMassActionReportBuilder.java` | Same |
| `market-test-support/src/main/java/com/soliscode/market/test/fix/builder/OrderMassCancelReportBuilder.java` | Same |

## Files to add

| Path | Purpose |
|---|---|
| `market-app/src/main/java/com/soliscode/market/app/config/ArtioWarmStandbyConfiguration.java` | Aeron Archive setup + Artio Library-side warm-standby wiring |
| `market-system-tests/src/test/java/com/soliscode/market/systemtest/ArtioWarmStandbySystemTest.java` | HA-topology smoke test (sub-second RTO, no participant reconnect) |
| `market-system-tests/src/test/java/com/soliscode/market/systemtest/ArtioDualEngineParityIT.java` | Final parity sweep — every outbound message type from every acceptor checked field-by-field against a recorded QFJ baseline |

## Configuration model — Aeron Archive (deferred from T-0120)

```yaml
market:
  artio:
    engine:
      message-store: aeron-archive
      archive:
        directory: /var/lib/market/aeron-archive
        local-archive-id: 1
        # Standby-side; T-0123 only
        replication:
          enabled: true
          source-archive-id: 1
          archive-address: aeron:udp?endpoint=standby:9099
```

## Tag-access rewire

ADR 024 estimated 660 inbound tag-access call sites; the refreshed 2026-05-21 count is **293 sites**. Per ADR 024's per-workstream estimate:

> Rewrite ~660 tag-access sites (mechanical, but easy to introduce bugs): 2 weeks

At 293 sites the work shortens proportionally to roughly 1 week. The rewrite is mechanical — `getString(Tag.FIELD)` ⇒ Artio's typed decoder accessor — but high-volume. Plan to do this in a single concentrated pass with a checklist per tag value.

## System-test rewire

115 system tests depend on `FixTestClient`. The migration shape:
1. Rewrite `FixTestClient` with the same public API (`awaitExecReport(clOrdId, Duration)`, `awaitMessage(msgType, Duration)`, etc.) but Artio-backed internals.
2. Run the full system-test suite; chase regressions.

ADR 024 §"Realistic migration cost" budgets 3–4 weeks for this chase. **In the first session of T-0123, assess whether `FixTestClient` rewire alone looks like >6 sessions** — if so, stop-and-report. The Artio TestKit's session-handler API may not map cleanly onto QFJ's `MessageCracker` patterns; that's where this risk lives.

## Perf-IT acceptance bars

| IT | Bar (T-0123 close) |
|---|---|
| `BrokerPathLatencyIT` (OE hot path) | Improve or hold vs. QFJ baseline (T-0037 numbers) |
| `MarketDataLatencyIT` | No regression from T-0121 numbers |
| `HotPathAllocationProfilingIT` | gc.alloc.rate.norm < 1.0 B/op (unchanged) |
| `ArtioWarmStandbySystemTest` | Sub-second RTO; no participant TCP reconnect on planned failover |

## Acceptance checklist

- [ ] Zero `quickfix.*` references in `market-session`, `market-admin`, `market-app`, `market-test-support`, `market-system-tests`.
- [ ] All 115 system tests pass under Artio.
- [ ] All `market-session` / `market-admin` / `market-app` unit tests pass.
- [ ] `BrokerPathLatencyIT` p99 inbound-to-outbound on the OE hot path improves or holds.
- [ ] No regression on `HotPathAllocationProfilingIT`.
- [ ] Full reactor `mvn install` BUILD SUCCESS with Checkstyle + ErrorProne + NullAway green across all 18 modules.
- [ ] `mvn test` green across all 18 modules.
- [ ] **HA-topology smoke test passes.** `ArtioWarmStandbySystemTest`: kill the primary mid-test; standby Library acquires the session; participant TCP connection preserved via virtual-IP failover; sub-second RTO.
- [ ] `ArtioDualEngineParityIT` final sweep validates field-level parity across every outbound message type.

## Stop-and-report conditions

1. `FixTestClient` rewire looks like >6 sessions on its own (assessed in T-0123's first session).
2. HA-topology smoke test fails — that's the load-bearing acceptance criterion.
3. Any acceptance bar from the table above is missed by the end of T-0123's planned scope.
