# Dive: T2-13 — ClOrdID Registry Durability After Session-Layer Restart

## Synthesis Summary

> "Rule D-1 states the registry persists across reconnects. If the session process crashes in Topology B/C and restarts, `OrderContextStore` may be empty. A client reconnecting without `ResetSeqNumFlag=Y` could reuse a ClOrdID that was accepted in the previous session lifetime without triggering D-1 duplicate detection."

---

## The Issue in Detail

### What the current text says

Rule D-1 (Feature 004 requirements.md, line 315):

> "Duplicate detection persists for the lifetime of the session connection; it resets only on session-level `Logon` with `ResetSeqNumFlag=Y`."

The phrase **"lifetime of the session connection"** is ambiguous. It could mean:
- **(A)** The dedup registry lives only as long as the current TCP session — cleared on disconnect
- **(B)** The dedup registry lives as long as the session process is running — cleared on process restart
- **(C)** The dedup registry is durable — rebuilt from persistent storage after process restart

A separate edge-case note (line 843) confirms reconnect behaviour: `ClOrdID registry resets on Logon with ResetSeqNumFlag=Y; otherwise persists across reconnects for the session` — this explicitly handles TCP reconnect, but still does not say what happens after a **process crash and restart**.

### What Feature 009 already specifies (and Feature 004 never references)

Feature 009 design.md §Session Layer OrderContext Log is unambiguous:

1. **Every** `NewOrderSingle` and `OrderCancelReplaceRequest` is appended to the `OrderContextStore` Chronicle Queue log as a 104-byte record. The record includes `clOrdId`, `sessionId`, and `eventType` (NEW / UPDATE / TERMINAL).

2. On restart: *"on restart, `OrderContextStore` replays all entries from the beginning of the log. TERMINAL entries mark orders that can be removed from the live map (they are retained in the secondary `clOrdId → orderId` index for D-1 duplicate detection)."*

3. TERMINAL entries are pruned after `market.session.clordid-dedup-window-hours` (default: 24 h) — not immediately and not on restart. This bound governs how far back the dedup registry reaches after recovery.

4. On startup, `RecoveryHealthIndicator` gates all Logon requests until replay completes. This means no client can submit a `NewOrderSingle` before the D-1 index is fully rebuilt.

**The registry is durable.** The synthesis concern — "OrderContextStore may be empty after crash" — is not a design defect; it is a documentation defect. Feature 009 specifies a complete durability mechanism; Feature 004 Rule D-1 simply never mentions it.

### Why the silence matters

An implementor reading only Feature 004 (the canonical source for D-1 behaviour) sees "lifetime of the session connection" and rationally concludes: *process restart clears the registry*. They might implement Rule D-1 as an in-memory `HashSet<String>` per session object, cleared when the session object is garbage-collected on disconnect or restart. This implementation passes all Feature 004 acceptance criteria as currently written — but it produces false negatives on D-1 after a crash-restart without `ResetSeqNumFlag=Y`.

The failure scenario:
1. Session accepts `NewOrderSingle` with `ClOrdID=ORD-001`; order fills; session records `TERMINAL` entry
2. Session process crashes (disk full, OOM, SIGKILL)
3. Session process restarts; implementor's in-memory `HashSet` is empty
4. Client reconnects without `ResetSeqNumFlag=Y` (correct — client did not reset their own sequence numbers)
5. Client submits a new `NewOrderSingle` with `ClOrdID=ORD-001` (reuse — perhaps a bug in client OMS)
6. D-1 check passes (empty registry) → **duplicate order accepted**

With the Chronicle Queue log replay design this scenario cannot happen — but that protection is invisible to the Feature 004 reader.

### The scope of the ambiguity across topologies

| Topology | Session process crash | Durability source |
|----------|----------------------|-------------------|
| A — single-process | Registry lost with process (by design; no Chronicle Queue log) | N/A — in-memory only; no restart recovery |
| B — distributed | Chronicle Queue log in `session-log-dir`; replay on restart | `OrderContextStore` log replay |
| C — multi-region | Same as B per region | Same |

Feature 004 does not distinguish topologies in Rule D-1. A single sentence referencing Feature 009's durability mechanism resolves the ambiguity for B and C. Topology A's in-memory behaviour is an accepted v1 limitation for single-process mode and should be stated explicitly.

---

## How Other Systems Handle This

### NASDAQ OMX / Nasdaq Matching Engine

NASDAQ's FIX gateway tracks `ClOrdID` uniqueness in a relational database (Oracle/PostgreSQL) per trading day. On gateway restart, the DB is the authoritative source; the in-memory index is rebuilt from a DB query scoped to today's date. The published specification states: *"ClOrdID must be unique within a trading day. Gateway restart does not reset ClOrdID uniqueness requirements."* This is the **durable** model.

### CME iLink 3.0

CME's gateway persists ClOrdID submission history in an internal store. The specification states: *"Tag 11 (ClOrdID) must be unique per day per session. A system restart does not affect the uniqueness requirement."* CME clients are explicitly told not to reuse ClOrdIDs across disconnects on the same trading day, regardless of restart.

### FIX 4.4 Specification (§4.2.2)

The FIX protocol spec says: *"ClOrdID must be unique during the day across all orders initiated within that day for a given FIX session, or alternatively, across all FIX sessions for a given business entity."* The spec implies **intra-day uniqueness** as the minimum requirement — with no exception for session restarts. The phrase "during the day" is calendar-day scoped, not session-lifetime scoped. Gateway implementors who scope it to TCP-connection lifetime are technically non-conformant with the FIX spec.

### QuickFIX/J (the library used in this design)

QFJ itself does not provide a ClOrdID dedup registry for inbound NOS messages; that is the application's responsibility. QFJ's `FileStore` persists FIX messages (for ResendRequest gap-fill) but not the D-1 dedup index. The application must rebuild the dedup index from application-level storage on restart — which is exactly what `OrderContextStore` log replay does.

### Symphony / Fidessa / ION OMS Platforms

Buy-side OMS platforms universally maintain ClOrdID spaces in durable databases. ClOrdID uniqueness is not session-lifetime scoped; it is guaranteed across restarts, typically for the full trading day or longer.

### Universal pattern: durability is the industry standard

Every production FIX venue that publishes a gateway specification states ClOrdID uniqueness as an intra-day obligation, not a per-connection obligation. The FIX spec agrees. Session restart does not reset the uniqueness requirement. The current design's Chronicle Queue log + replay mechanism aligns with industry standard; the documentation just needs to say so.

---

## Recommendation

**The design is correct. The fix is purely documentation — one sentence added to Rule D-1, plus a cross-reference note.**

### What to change

**Feature 004 requirements.md — Rule D-1:**

Replace:

> "Duplicate detection persists for the lifetime of the session connection; it resets only on session-level `Logon` with `ResetSeqNumFlag=Y`."

With:

> "Duplicate detection persists across TCP reconnects and session-process restarts. The registry is rebuilt from `OrderContextStore` on startup (see Feature 009 §Session Layer OrderContext Log); Logon requests are gated until rebuild completes. Detection coverage extends back `market.session.clordid-dedup-window-hours` (default: 24 h) from the current time — `ClOrdID` values from orders that terminated before that window are not detected as duplicates. The registry resets only on session-level `Logon` with `ResetSeqNumFlag=Y`."
>
> *In Topology A (single-process), `OrderContextStore` is in-memory only; D-1 detection is session-process-lifetime scoped. A crash and restart without `ResetSeqNumFlag=Y` clears the registry. This is a declared v1 limitation for Topology A.*

### No other files need to change

Feature 009 already fully specifies the durability mechanism. The edge-case note at line 843 of Feature 004 correctly describes TCP reconnect behaviour; no change needed there. No new acceptance criteria are required — AC-PT-96 and AC-PT-97 cover the normal case; a crash-restart durability AC could be added as polish but is not needed to unblock implementation.

---

## Summary

| Aspect | Finding |
|--------|---------|
| Is the design broken? | No — Feature 009 already specifies full durability via Chronicle Queue log replay |
| Is the registry durable across crash-restart? | Yes — rebuilt before first Logon, bounded by `clordid-dedup-window-hours` (default 24 h) |
| Is this documented in Feature 004? | No — "lifetime of the session connection" implies process-lifetime scope, not durable |
| Industry standard? | Yes — all major venues guarantee ClOrdID uniqueness is intra-day, not per-connection |
| Fix | Replace ambiguous phrase in Rule D-1 with explicit durability statement + Topology A caveat |
| Files to change | `docs/system-design/features/004-pre-trade-checks/requirements.md` only |
