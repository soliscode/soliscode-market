# FIX Protocol — Version Overview

## Version Timeline

| Version | Year | Key Additions |
|---------|------|---------------|
| FIX 4.0 | 1992 | Original equities protocol |
| FIX 4.1 | 1995 | Minor enhancements |
| FIX 4.2 | 1998 | Market data, IOI, order lists |
| FIX 4.3 | 2001 | Multi-leg orders, cross-currency, QuoteCancel |
| FIX 4.4 | 2003 | Two-character MsgType namespace, RFQ/quote messages, collateral, position management, TradeCaptureReport, multi-byte fields |
| FIX 5.0 | 2006 | Session/application layer split; application layer only (requires FIXT 1.1 for session) |
| FIX 5.0 SP1 | 2008 | Complex events, strategy parameters, credit default swaps |
| FIX 5.0 SP2 | 2009 | Current production version; further asset class extensions |
| FIXT 1.1 | 2006 | New session layer; carries FIX 5.0+ application messages |

---

## The FIX 5.0 / FIXT 1.1 Split

FIX 5.0 separated the protocol into two independent layers:

```mermaid
graph TD
    subgraph fix44["FIX 4.4 and earlier  (BeginString = FIX.4.4)"]
        monolithic["Session + Application (monolithic)"]
    end

    subgraph fix50["FIX 5.0 and later"]
        appLayer["Application Layer — FIX 5.0 / 5.0 SP1 / SP2\nApplVerID = FIX50 (tag 1128)"]
        sessionLayer["Session Layer — FIXT 1.1\nBeginString = FIXT.1.1"]
        appLayer --> sessionLayer
    end
```

### BeginString Values

| BeginString | Meaning |
|-------------|---------|
| `FIX.4.2` | FIX 4.2 (session + application) |
| `FIX.4.3` | FIX 4.3 (session + application) |
| `FIX.4.4` | FIX 4.4 (session + application) |
| `FIXT.1.1` | FIXT 1.1 session layer; ApplVerID (tag 1128) specifies application version |

### ApplVerID Values (tag 1128 — FIXT 1.1 only)

| Value | Application Version |
|-------|-------------------|
| `2` | FIX 4.0 |
| `3` | FIX 4.1 |
| `4` | FIX 4.2 |
| `5` | FIX 4.3 |
| `6` | FIX 4.4 |
| `7` | FIX 5.0 |
| `8` | FIX 5.0 SP1 |
| `9` | FIX 5.0 SP2 |

### DefaultApplVerID (tag 1137 — in Logon, FIXT 1.1)

The `DefaultApplVerID` field in the Logon message sets the default application version for all messages in the session. Individual messages may override this with `ApplVerID` (tag 1128).

---

## Session Messages: FIX 4.4 vs FIXT 1.1

The FIXT 1.1 session messages are functionally identical to FIX 4.4 session messages with these differences:

| Difference | FIX 4.4 | FIXT 1.1 |
|-----------|---------|---------|
| BeginString | `FIX.4.4` | `FIXT.1.1` |
| Logon: specify app version | Not applicable | `DefaultApplVerID` (tag 1137) required |
| Per-message app version | Not applicable | `ApplVerID` (tag 1128) optional |
| RefApplID (in Reject) | Not present | `RefApplID` (tag 1130) added |
| Encryption | `EncryptMethod` (tag 98) | Same |

All other session message types (Heartbeat, TestRequest, ResendRequest, Reject, SequenceReset, Logout) have the same structure and field set between FIX 4.4 and FIXT 1.1.

---

## Key Changes by Version Relevant to Electronic Trading

### FIX 4.4 vs FIX 4.2/4.3

| Area | Change |
|------|--------|
| MsgType namespace | Two-character MsgType values added (AA, AB, AC … BH) expanding from ~50 to ~100+ message types |
| ExecTransType (tag 20) | **Removed** — was required in FIX 4.2/4.3 on every ExecutionReport; absent in FIX 4.4+ |
| ExecType values | `F=Trade`, `G=Trade Correct`, `H=Trade Cancel`, `I=Order Status` added |
| RFQ messages | MassQuoteAcknowledgement (35=b), QuoteStatusReport (35=AI), QuoteResponse (35=AJ), QuoteRequestReject (35=AG) added |
| QuoteCancel (35=Z) | Added in FIX 4.3; present in FIX 4.4 |
| TradeCaptureReport (35=AE) | Added in FIX 4.3; enhanced in FIX 4.4 |
| Parties component | `NoPartyIDs` repeating group (tags 453/448/447/452) replaces older ClientID/ExecBroker fields |
| Instrument component | Consolidated security identification into `Instrument` component block |
| LastShares → LastQty | Tag 32 renamed from `LastShares` to `LastQty` |
| Multi-leg | `NewOrderMultileg` (35=AB), `MultilegOrderCancelReplace` (35=AB) |
| Collateral | New collateral management messages (AX–BA) |
| Position management | New position management messages (AL–AP) |

### FIX 5.0 vs FIX 4.4

| Area | Change |
|------|--------|
| Session layer | Moved to FIXT 1.1; FIX 5.0 is application-layer only |
| ExecTransType (tag 20) | Not present (was already removed in 4.4) |
| ExecType | Added `W = Triggered or Activated by System` |
| OrderCapacity (tag 528) | Replaces older CustOrderCapacity patterns |
| Complex events | New tags for barrier/trigger events on options |
| Strategy parameters | `NoStrategyParameters` repeating group |
| Short sale marking | `ShortSaleExemptionReason` (tag 1688) added |
| Party role expansion | Additional party roles (tag 452 values) |
| Algorithmic trading | `AlgoID`, `AlgoParams` added |
| Regulatory reporting | Additional regulatory fields for MiFID II, Dodd-Frank |
| Average price groups | `NoOrders` group for allocation linking |

### FIX 5.0 SP2 vs FIX 5.0

| Area | Change |
|------|--------|
| CDS/credit derivatives | Credit default swap specific fields |
| FX swap | Enhanced FX swap message support |
| Order mass actions | `OrderMassActionRequest` (35=CA), `OrderMassActionReport` (35=BZ) |
| Regulatory reporting | `ComplianceID` and related regulatory fields |
| Swap execution | SEF (Swap Execution Facility) workflow support |

---

## Backwards Compatibility

FIX is largely additive and backwards-compatible within major version families:
- A FIX 4.4 counterparty can usually communicate with a FIX 4.2 counterparty using only the 4.2 message subset
- FIX 5.0 with FIXT 1.1 is **not** directly compatible with FIX 4.4 without a protocol bridge or dual-acceptor setup
- Running a FIX 4.4 acceptor alongside a FIXT 1.1 acceptor on separate ports is the standard approach for systems supporting both generations

---

## This Project's Version Usage

| Port | Version | Messages |
|------|---------|---------|
| Order entry port (default 9876) | FIX 4.4 | Order entry, executions, session management |
| RFQ port (default 9879) | FIX 4.4 | Quote request/response lifecycle |
| Market data port (default 9877) | FIX 4.4 | Market data snapshots |
