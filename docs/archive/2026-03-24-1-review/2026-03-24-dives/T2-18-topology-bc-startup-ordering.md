# T2-18 Dive: Topology B/C Startup Ordering Undocumented

**Review date:** 2026-03-24
**Tag:** T2-18
**Reviewers:** Architecture (condition 17), Runbook (operational gap)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

Architecture section 3.7 documents the crash-recovery sequence for each individual process in Topology B/C (sequencer replay, matching snapshot/replay, session layer event-log catch-up) but says nothing about the **ordering constraint between processes at startup**. Two specific gaps: (1) it is unspecified whether the session layer must gate its FIX acceptor on sequencer availability — a client could log in and submit orders before the sequencer is reachable, and the system's response is undefined; (2) the retry/backoff policy for sequencer unavailability when the session layer first connects is entirely absent. An implementor reading only section 3.7 cannot determine what prevents a FIX client from submitting an order to a session layer that has no live sequencer connection.

---

## Detailed Explanation

### What section 3.7 does and does not cover

Section 3.7 shows the crash-recovery sequence as three independent subgraphs (sequencer startup, matching startup, session layer startup) with no explicit ordering dependency drawn between them. The notes add: "The sequencer may resume accepting and logging new commands before the matching process finishes recovery" — confirming the sequencer can start before matching, which is desirable and correct. But there is no equivalent statement for the session layer's relationship to the sequencer.

**The FIX acceptor gate (what exists):** Feature 014 Rule SL-04 establishes that the session layer gates all new `Logon` requests until:
- `OrderContextStore` rebuild is complete, AND
- Event log catch-up to the current tail is complete, AND
- The matching layer has emitted `RECOVERED`

**What is not gated:** There is no stated requirement that the session layer must also have an established connection to the sequencer before opening the FIX acceptor. The session layer can complete all three existing gate conditions independently of sequencer availability (the sequencer is not involved in `OrderContextStore` rebuild or event log catch-up). If the sequencer starts after the session layer, or if the sequencer is briefly down after initial connection, the session layer may have an open FIX acceptor with no live sequencer link.

### The sequencer unavailability path

When a FIX client sends a `NewOrderSingle` and the session layer has no live sequencer connection:
- The session thread constructs a `MatchingCommand` and calls `sequencerTransport.submit()`.
- If the underlying TCP socket to the sequencer is not connected: the call blocks, throws, or returns false — depending on the transport implementation.
- The existing inbound queue overflow policy (reject with `OrdRejReason=99, Text="Throttled — internal queue full"`) does **not** cover TCP-level unavailability — it only covers a full `MpscArrayQueue`.
- The behavior on transport-layer unavailability is undefined.

There are two design choices:
1. **Preventive gating** — do not open the FIX acceptor until the sequencer connection is established. Clients cannot log in until the full stack is ready.
2. **Late rejection** — open the FIX acceptor regardless, but reject any order submission attempt until the sequencer connection is live, with a specific `OrdRejReason`.

### Why gating is the correct approach for an exchange

Opening the FIX acceptor without a live sequencer link creates a silent failure mode: clients log in successfully (their FIX sequence numbers advance), but every order is rejected. When the sequencer reconnects, those FIX sequence numbers have diverged. The clients must then resynchronize sequence numbers (`ResendRequest` / `SequenceReset`). This is operationally messy and can confuse participants who expect a clean startup.

Gating the FIX acceptor on sequencer availability ensures clients cannot log in until the full stack is ready. This is operationally clean: a client either cannot connect at all (TCP refused), or connects to a fully functional system. This is the universal model used by production exchanges.

### The retry/backoff policy gap

The session layer connects to the sequencer via TCP at startup. If the sequencer is not yet running:
- First connection attempt fails.
- Should the session layer retry? If so, with what backoff? With what maximum attempts?
- Should operator action be required after N failures?
- Does the session layer stay in a "waiting for sequencer" state indefinitely, or does it eventually FATAL?

The persistence feature (Feature 009) documents a retry policy for the event log relay: `event-log-relay.backoff-initial-ms`, `event-log-relay.backoff-max-ms`, `connect-timeout-ms`. No equivalent configuration exists for the session→sequencer connection.

---

## How Similar Systems Handle It

### CME Globex

CME Globex's iLink3 session layer enforces a strict startup order: the sequencing and matching infrastructure must be in `RECOVERY_COMPLETE` state before the iLink gateway begins accepting `NewOrderSingle` connections. The gateway has a `/health` endpoint that returns `503 Service Unavailable` until all upstream dependencies (sequencer, matching engine) have signaled readiness. Client connection attempts during startup receive a TCP reset, not a FIX reject.

### LSEG MillenniumIT

LSEG's operational runbook for Millennium Exchange specifies startup order: (1) persistence services and Chronicle Queue processes, (2) matching engine (awaits `RECOVERED` signal), (3) session gateway (opens FIX acceptor only after matching signals READY and the command log appender is healthy). The runbook explicitly states: "The order entry gateway must not open client connections until the matching engine has completed recovery and the command log connection has been verified."

### NASDAQ OUCH/ITCH

NASDAQ's matching infrastructure follows a dependency-ordered startup: the order entry gateway blocks its `Logon` acceptance until both (a) the matching engine has replayed its journal and signaled READY, and (b) the order entry gateway's own TCP connection to the sequencer/matching backend is established and healthy. The gate is a single `READY` signal from the backend orchestrator.

### NYSE Pillar

NYSE Pillar's gateway startup sequence requires a "trading session initialization" handshake from the matching backend before the gateway opens TCP listener ports for client connections. This is documented in the NYSE Pillar gateway technical specification: "The gateway will not open client-facing ports until it receives a `SESSION_INIT_OK` from the Pillar trading engine."

### General pattern

Every production exchange implements a form of "backend readiness gate" before opening client connections. The gate conditions are: matching engine RECOVERED, sequencer reachable and accepting appends, all persistence paths healthy. The session layer's client-facing port is the last component to open.

---

## Recommendation

### Add a startup ordering subsection to architecture section 3.7

The synthesis recommendation is to add a startup ordering section to §3.7. The section should add:

**1. Canonical startup order table:**

| Step | Process | Precondition | Notes |
|------|---------|--------------|-------|
| 1 | Sequencer | Disk accessible, command log readable | Resumes from log tail seqNo + 1 |
| 2 | Matching (primary) | Sequencer running + reachable | Loads snapshot, replays log, signals RECOVERED |
| 3 | Matching (standby) | Sequencer running + reachable | Same recovery as primary; writes to local event log; routes events to null sink |
| 4 | Session layer | Matching RECOVERED + event log accessible + **sequencer TCP connection established** | Rebuilds OrderContextStore, catches up event log, then opens FIX acceptor |
| 5 | Market data | Matching running (BookChanged stream available) | Can start in parallel with matching recovery; serves no clients until DepthCache populated |
| 6 | RFQ engine | RFQ sequencer running + reachable | Same pattern as matching; RFQ session layer waits for RFQ engine RECOVERED |

Step 4 adds the missing sequencer gate condition.

**2. Session layer gate conditions (complete list):**

The FIX acceptor is opened only after ALL of the following are satisfied:
- `OrderContextStore` fully rebuilt from Chronicle Queue log (SL-01)
- Event log catch-up complete to current tail (SL-03, SL-04)
- Matching layer `RECOVERED` signal received (SL-04, AC-SL-17)
- **Sequencer TCP connection established and healthy** (new — the connection is tested with a lightweight probe before the acceptor opens)

**3. Sequencer connection retry policy:**

At session layer startup, `SequencerConnectionManager` attempts to establish the TCP connection to the sequencer:
- Initial connect timeout: `market.sequencer.connect-timeout-ms` (default: 5000)
- Retry backoff: initial `market.sequencer.backoff-initial-ms` (default: 100), doubling up to `market.sequencer.backoff-max-ms` (default: 10000)
- The session layer remains in startup/gated state during retries; the FIX acceptor port is not opened
- If the sequencer is unreachable for more than `market.sequencer.startup-max-wait-seconds` (default: 120), the session process logs FATAL and exits — it cannot function without the sequencer

**4. Sequencer unavailability mid-operation:**

If the sequencer connection drops after the session layer is already serving clients:
- In-flight `submit()` calls on the transport fail immediately (no blocking, no queue drain)
- The failing `submit()` causes the session thread to reject the order with `ExecutionReport(OrdStatus=Rejected, OrdRejReason=0, Text="Sequencer unavailable — order not accepted")`
- `SequencerConnectionManager` begins reconnecting with the same backoff policy as at startup
- During the reconnect window, all new `NewOrderSingle` and `OrderCancelReplaceRequest` messages are rejected with the same error; `OrderCancelRequest` messages are also rejected (the sequencer is required to route cancels)
- Resting orders in the matching layer are unaffected; they continue to match
- Once the sequencer reconnects, new orders are accepted normally; no backfill is needed for orders rejected during the outage window

**5. Cross-reference to §3.7 diagram:**

Update the §3.7 diagram to add an explicit ordering dependency edge: sequencer startup → session layer gate.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `architecture.md` | Section 3.7 | Add startup ordering table (Steps 1–6) and FIX acceptor gate conditions list (add sequencer connection as gate condition) |
| `architecture.md` | Section 3.7 | Add sequencer connection retry policy subsection |
| `architecture.md` | Section 3.7 | Add sequencer unavailability mid-operation behavior subsection |
| `architecture.md` | Section 3.7 | Update §3.7 Mermaid diagram to show sequencer → session ordering dependency |
| `architecture.md` | Config schema | Add `market.sequencer.connect-timeout-ms`, `market.sequencer.backoff-initial-ms`, `market.sequencer.backoff-max-ms`, `market.sequencer.startup-max-wait-seconds` |
