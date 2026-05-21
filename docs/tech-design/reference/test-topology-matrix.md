# Test Topology Matrix

Maps every system-test class to the topology it exercises, the functional area it covers, and whether a Topology B counterpart exists where the Topology A scenario is the canonical one.

## Topology Summary

| Label | Config key | Transport | Persistence | Relay |
|-------|-----------|-----------|-------------|-------|
| **A** | `SINGLE_PROCESS` | `InProcessTransport` | disabled | — |
| **B** | `MULTI_PROCESS_LOCAL` | `InProcessTransport` (test) / Chronicle Queue (prod) | enabled | — |
| **B-Relay** | `MULTI_PROCESS_LOCAL` | dual-context: primary + relay | enabled | yes |
| **C-Relay** | `MULTI_PROCESS_LOCAL` | dual-context: primary + relay | enabled | yes (Topology C) |

---

## Topology A — core matching & order lifecycle

| Test class | Functional area |
|-----------|----------------|
| `NewOrderSystemTest` | Order acceptance, ack, reject |
| `FullMatchSystemTest` | Full-quantity limit match |
| `PartialMatchSystemTest` | Partial fill, residual resting |
| `PriceTimePrioritySystemTest` | CLOB price/time ordering |
| `OrderCancelSystemTest` | Cancel lifecycle |
| `OrderCancelReplaceSystemTest` | Cancel-replace, priority rules |
| `CancelReplaceFieldValidationSystemTest` | CR field-level rejection |
| `IOCOrderSystemTest` | Immediate-Or-Cancel execution |
| `FOKOrderSystemTest` | Fill-Or-Kill execution |
| `IcebergOrderSystemTest` | Iceberg display / replenishment |
| `MinQtyOrderSystemTest` | MinQty enforcement |
| `StopOrderSystemTest` | Stop/stop-limit trigger logic |
| `PegOrderSystemTest` | Peg order midpoint tracking |
| `SelfMatchPreventionSystemTest` | SMP CANCEL_BOTH by account |
| `TradeBustSystemTest` | Trade bust / order correction |
| `TradingStateSystemTest` | Trading-phase gate enforcement |
| `AuctionLifecycleSystemTest` | Auction open/close lifecycle |
| `AuctionStateGateSystemTest` | Auction order-type state gates |
| `MarketPhasesAuctionsSystemTest` | Phase transitions + per-instrument isolation |

## Topology A — market data

| Test class | Functional area |
|-----------|----------------|
| `MarketDataDepthSystemTest` | Depth-of-book snapshot |
| `MarketDataAfterFillSystemTest` | Book update after trade |
| `MarketDataLifecycleSystemTest` | Subscribe/unsubscribe lifecycle |
| `MarketDataIncrementalSystemTest` | Incremental market-data feed |
| `MarketDataBackPressureSystemTest` | Back-pressure / slow subscriber |

## Topology A — session & connectivity

| Test class | Functional area |
|-----------|----------------|
| `SessionLogonLogoutSystemTest` | FIX logon/logout handshake |
| `MultiSessionSystemTest` | Multi-session concurrent orders |
| `CancelOnDisconnectSystemTest` | Cancel-on-disconnect on session loss |
| `DropCopySystemTest` | Drop-copy session delivery |

## Topology A — pre-trade & risk

| Test class | Functional area |
|-----------|----------------|
| `PreTradeCheckSystemTest` | Pre-trade validation rules |
| `PreTradeRiskLimitSystemTest` | Risk-limit enforcement |
| `FatFingerSystemTest` | Fat-finger / price-collar rejection |
| `OtrRejectSystemTest` | OTR reject flow |

## Topology A — RFQ

| Test class | Functional area |
|-----------|----------------|
| `RfqSystemTest` | RFQ full lifecycle |
| `RfqMinDealerWindowSystemTest` | Minimum-dealer-window configuration |

## Topology A — admin & operations

| Test class | Functional area |
|-----------|----------------|
| `AdminApiSystemTest` | Admin REST API smoke |
| `AdminHaltResumeSystemTest` | Halt/resume via admin command |
| `AdminInstrumentRestSystemTest` | Instrument management REST |
| `AdminMembershipRestSystemTest` | Firm/account membership REST |
| `AdminRestAuthSystemTest` | Admin REST auth/authorization |
| `DynamicSessionAcceptanceSystemTest` | Dynamic session acceptance via admin |
| `KillSwitchSystemTest` | Kill-switch engages immediately |
| `RateLimitSystemTest` | Rate-limit enforcement |
| `EndOfDaySystemTest` | EOD processing pipeline |
| `EodResetSystemTest` | EOD reset and book clear |

---

## Topology B — SBE serialization coverage

Each Topology B test mirrors a Topology A scenario to verify that the relevant fields
survive SBE encoding through Chronicle Queue without loss or truncation.

| Test class | Mirrors (Topology A) | What SBE encoding is verified |
|-----------|---------------------|-------------------------------|
| `TopologyBSmokeTest` | `FullMatchSystemTest`, `PartialMatchSystemTest` | Basic order routing end-to-end |
| `TopologyBCancelReplaceSystemTest` | `OrderCancelReplaceSystemTest` | CancelReplace fields (OrigClOrdId, new Price/Qty) |
| `TopologyBStopOrderSystemTest` | `StopOrderSystemTest` | `StopPx` field encoding, stop-list trigger |
| `TopologyBMarketDataDepthSystemTest` | `MarketDataDepthSystemTest` | `BookChanged` event serialization, depth levels |
| `TopologyBSmpSystemTest` | `SelfMatchPreventionSystemTest` | Account-ID encoding, CANCEL_BOTH SMP mode |

## Topology B — persistence & HA

| Test class | Functional area |
|-----------|----------------|
| `PersistenceRecoverySystemTest` | Event-log and context-log crash recovery |
| `PersistenceRestartSystemTest` | Clean restart with resting orders from snapshot |
| `SessionHaFailoverSystemTest` | Session-layer HA failover |
| `SessionHaFailoverCrashAndPromoteSystemTest` | Hard crash + standby promotion |
| `MatchingHaFailoverSystemTest` | Matching-engine HA failover |
| `MarketDataHaFailoverSystemTest` | Market-data layer HA failover |

---

## Topology B-Relay — relay topology

| Test class | Functional area |
|-----------|----------------|
| `MarketDataRelayTopologySystemTest` | Market-data relay (B primary → relay) |
| `MembershipServiceB2ITest` | Membership service integration (B) |
| `SystemConfigServiceB2ITest` | System config service integration (B) |

## Topology C-Relay — relay topology

| Test class | Functional area |
|-----------|----------------|
| `MarketDataRelayTopologyCSystemTest` | Market-data relay (C primary → relay) |

---

## Topology B coverage gaps

The following Topology A functional areas have **no** Topology B counterpart.
Adding coverage here would verify the corresponding SBE field encoding survives persistence.

| Topology A test | Missing B coverage | Key SBE fields at risk |
|----------------|--------------------|------------------------|
| `IOCOrderSystemTest` | `TopologyBIocSystemTest` | `TimeInForce`, expiry fields |
| `FOKOrderSystemTest` | `TopologyBFokSystemTest` | `TimeInForce` |
| `IcebergOrderSystemTest` | `TopologyBIcebergSystemTest` | `DisplayQty`, replenishment |
| `MinQtyOrderSystemTest` | `TopologyBMinQtySystemTest` | `MinQty` field |
| `PegOrderSystemTest` | `TopologyBPegSystemTest` | `PegType`, `PegOffset`, `PegLimitPrice` |
| `TradeBustSystemTest` | `TopologyBTradeBustSystemTest` | Bust event SBE fields |
| `DropCopySystemTest` | `TopologyBDropCopySystemTest` | Drop-copy event routing |
| `PreTradeCheckSystemTest` | `TopologyBPreTradeSystemTest` | Reject reason encoding |
| `AuctionLifecycleSystemTest` | `TopologyBAuctionSystemTest` | Auction event type fields |
