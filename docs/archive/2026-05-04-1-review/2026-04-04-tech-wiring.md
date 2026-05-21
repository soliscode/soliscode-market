# Tech Review: Wiring and Configuration — 2026-04-04

> Reviewer: .ai/agents/tech-review/wiring-reviewer.md

## Review Status: BLOCKED

6 blocking issues, 8 conditions.

---

## Blocking Issues

**B-1: `MatchingAdminCommandHandler` and `MarketDataAdminCommandHandler` beans never defined**

`AdminConfiguration` Topology A wires `InProcessAdminTransport` beans requiring `matchingAdminHandler` and `marketDataAdminHandler` constructor arguments. Neither class exists in any module design. `AdminCommandProcessor` handles sequenced commands from the log but not direct in-process admin queries. Startup fails with `NoSuchBeanDefinitionException`.

**Fix:** Define `MatchingAdminCommandHandler` in `market-matching` (or document that `AdminCommandProcessor` handles both sequenced and direct queries) and `MarketDataAdminCommandHandler` in `market-marketdata`.

---

**B-2: `AdminTransportConfig` record missing host/port fields for Topology B/C**

The record contains only `type`, `timeoutMs`, and `tls`. But `AdminConfiguration` socket beans call `adminProperties.transport().sequencerHost()`, `.sequencerPort()`, etc. — 8 fields that don't exist. Hard compile-time failure in Topology B/C.

**Fix:** Expand `AdminTransportConfig` with host/port fields per target process, or source from the existing config table in Feature 021 requirements.

---

**B-3: `InstrumentProcessor` and `AdminCommandProcessor` beans have no `@Bean` methods**

`MatchingConfiguration` §2 says it wires `InstrumentProcessor` instances but §4.4 bean code does not create them. `MdSbeInstrumentRouter` receives `List<InstrumentProcessor>` by injection with no provider. Same for `AdminCommandProcessor`.

**Fix:** Add `@Bean` methods that construct `InstrumentProcessor` instances (one per shard/thread) and `AdminCommandProcessor` in `MatchingConfiguration`.

---

**B-4: `AuditConfiguration.tradeRecordWriter()` topology-blind**

Always constructs `TradeRecordWriter` unconditionally. `TradeRecordWriter` is an interface — not instantiable. Should select `FileTradeRecordWriter` (Topology A) or `JdbcTradeRecordWriter` (Topology B/C).

**Fix:** Add topology-conditional bean selection.

---

**B-5: `DuplicateEventFilter` injection target not documented**

Bean is created unconditionally but its injection target (which class receives it) is never specified. In Topology A it is never primed — design does not confirm this is safe.

**Fix:** Document injection target and confirm null-safe behavior in Topology A.

---

**B-6: `LeaseConfiguration` listed in §2 inventory but does not exist in §4 bean definitions**

Lease beans are actually split across `TopologyAConfiguration`, `TopologyBCConfiguration`, `MatchingConfiguration`, `RfqConfiguration`, and `MarketDataConfiguration`. The §2 inventory entry is stale.

**Fix:** Remove `LeaseConfiguration` from §2 inventory or consolidate lease bean creation into a single class.

---

## Conditions

**C-1:** Duplicate `preTradeValidator()` bean in both `SessionConfiguration` and `PreTradeConfiguration` → `NoUniqueBeanDefinitionException`. Remove from `SessionConfiguration`.

**C-2:** `market.sequencer.*` config keys (connect-timeout, backoff, drain-timeout, lease-key) referenced in architecture but absent from `MarketProperties`. Add `Sequencer` nested record.

**C-3:** `market.matching.max-price-levels-per-instrument` referenced in architecture but absent from `MarketProperties.Matching`.

**C-4:** `fillEventQueue` conditional uses fragile `@ConditionalOnExpression` string-contains on raw property. Replace with typed condition.

**C-5:** `@ConditionalOnBean(FirmRegistry.class)` is always true (FirmRegistry always created). Misleading guard on firm-level risk beans.

**C-6:** `ExecIdGenerator` reads `persistence().eventLogPath()` unconditionally — null in Topology A. NPE risk.

**C-7:** Duplicate `PasswordAuthenticator` bean in both `SecurityConfiguration` and `SessionConfiguration`.

**C-8:** Stop-trigger config keys (`stop-trigger-mode`, `stop-trigger-batch-size`, etc.) absent from `MarketProperties.Matching`.

---

## Bean Completeness Gaps

| Missing Bean | Where Referenced | Expected Location |
|---|---|---|
| `MatchingAdminCommandHandler` | `AdminConfiguration` Topology A | `market-matching` — not listed |
| `MarketDataAdminCommandHandler` | `AdminConfiguration` Topology A | `market-marketdata` — not listed |
| `AdminCommandProcessor` | `market-matching` docs | `MatchingConfiguration` — absent |
| `InstrumentProcessor` instances | `MdSbeInstrumentRouter` constructor | `MatchingConfiguration` — absent |
| `RfqCommandConsumer` | §2 RfqConfiguration inventory | §4.5 bean code — absent |
| `RfqEventPublisher` | §2 inventory | §4.5 — absent |
| `DealerRouter` | §2 inventory | §4.5 — absent |
| `RfqTimerCommandPublisher` | §2 inventory | §4.5 — absent |
| `SelectionTimeoutMonitor` | java-conventions, feature 011 | No `@Bean` anywhere |
| `NegotiationTimeoutMonitor` | java-conventions | No `@Bean` anywhere |

---

## Topology Wiring Matrix

| Check | Topology A | Topology B/C |
|-------|-----------|--------------|
| Transport type | `InProcessTransport` ✓ | `SocketTransport`/`HighPerfTransport` ✓ |
| Codec | None (object refs) ✓ | `SbeCodec`/`TextCodec` ✓ |
| Sequencer | `EmbeddedSequencer` ✓ | `SequencerLogTransport` (Chronicle Queue) ✓ |
| Persistence | Disabled ✓ | Required ✓ |
| Lease | `InMemoryLeaseManager` ✓ | `EtcdLeaseManager` ✓ |
| Admin transport | `InProcessAdminTransport` (B-1 gap) | `SocketAdminTransport` (B-2 gap) |

---

## Config Key Gaps (in `MarketProperties`)

| Missing Key | Referenced In |
|---|---|
| `market.sequencer.connect-timeout-ms` | architecture §3.7.3 |
| `market.sequencer.backoff-initial-ms` | architecture §3.7.3 |
| `market.sequencer.backoff-max-ms` | architecture §3.7.3 |
| `market.sequencer.startup-max-wait-seconds` | architecture §3.7.3 |
| `market.sequencer.drain-timeout-ms` | architecture §3.14 |
| `market.matching.stop-trigger-mode` | architecture §3.4 |
| `market.matching.stop-trigger-batch-size` | architecture §3.4 |
| `market.matching.stop-cascade-depth-limit` | architecture §3.4 |
| `market.matching.stop-trigger-fan-out-limit` | architecture §3.4 |
| `market.matching.max-price-levels-per-instrument` | architecture §5 |
| `market.admin.transport.{target}-host/port` (8 fields) | AdminConfiguration B/C |

---

## Startup Sequence Assessment

- Topology A: Correctly sequenced (15 steps). Recovery health marked UP immediately (correct — no recovery needed).
- Topology B/C: One misleading step — "Start SequencerProcessor thread" — the sequencer is a separate process, not started by `market-app`.

## Shutdown Sequence Assessment

- Correctly ordered. One gap: `fillEventQueue` drain step does not note the queue may not exist when LAST_TRADE/SESSION_STATS disabled.

---

## Design-Level Recommendations

1. **Define `MatchingAdminCommandHandler` and `MarketDataAdminCommandHandler` (B-1)** — highest priority. Without these, Topology A admin wiring fails.
2. **Add admin host/port fields to `AdminTransportConfig` (B-2)** — Topology B/C admin wiring fails.
3. **Add `InstrumentProcessor` and `AdminCommandProcessor` bean methods (B-3)** — core matching wiring incomplete.
4. **Make `tradeRecordWriter()` topology-aware (B-4).**
5. **Consolidate lease wiring: remove stale `LeaseConfiguration` from §2 (B-6).**
6. **Remove duplicate bean definitions: `preTradeValidator` (C-1), `PasswordAuthenticator` (C-7).**
7. **Add `Sequencer` nested record and stop-trigger fields to `MarketProperties` (C-2, C-3, C-8).**
