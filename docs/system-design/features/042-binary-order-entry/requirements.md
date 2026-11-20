# Feature 042 — Binary Order Entry (FIXP + SBE): Requirements

> See [design.md](design.md) for the approach. Decision recorded in
> [ADR 050](../../system/decisions/050-binary-order-entry-fixp.md).

---

The venue accepts order entry over a second wire protocol: the FIX Trading Community's FIX
Performance Session Layer (FIXP 1.1) with Simple Binary Encoding (SBE 1.0) application messages,
framed by the Simple Open Framing Header (SOFH). The binary path is a peer of the FIX 4.4 tag-value
path, not a variant of it: it has its own port and session layer, and shares with FIX everything
from the protocol-neutral order-entry views downward (validation, order contexts, command building,
dispatch, report building). For order entry (new, cancel, replace, mass cancel and their reports) a
client sees the same venue behaviour on either protocol. The FIX session's other services
(SecurityStatus, order mass status, SecurityList and SecurityDefinition, RFQ, drop copy) are not on
the binary path (design §1, §12).

Each rule prescribes one observable behaviour. "Equal to FIX 4.4" means: for the same session
settings, reference data and request sequence, the same commands reach matching and the same
outcomes come back (order states, ExecType, OrdStatus, quantities, prices, reject reasons and
texts), differing only in encoding.

## Rules

### FXS — FIXP session establishment and termination

| ID | Rule |
|----|------|
| FXS-1 | The binary acceptor listens on its own port, off by default. FIX order entry is unchanged whether it is on or off. |
| FXS-2 | Every frame starts with a SOFH (4-byte message length, 2-byte encoding type `0xEB50`, SBE 1.0 little-endian). A frame with another encoding type, or a length outside `[header, max-frame]` (header: the SOFH and the SBE message header, 14 bytes), ends the connection without a reply. |
| FXS-3 | The first message on a connection is Negotiate or Establish. Anything else ends the connection with Terminate (UnspecifiedError, `Not negotiated` or `Not established`). Every Terminate uses the standard schema's codes only (design §3.5). |
| FXS-4 | Negotiate names a session id (UUID), a timestamp, the client's flow (Idempotent is the only one accepted for order entry) and credentials naming a configured order-entry session. The venue answers NegotiationResponse (server flow Recoverable) or NegotiationReject with the standard code (credentials, flow type not supported, duplicate id, unspecified) and a text. |
| FXS-5 | A session is identified for its lifetime by its session id. With no connection established, negotiating a new session id for the same configured session starts a new FIXP session (both directions numbered from 1); the old one ends, and every report it stored but never wrote to a connection becomes the new session's first messages. A session id used before in the trading day is refused (duplicate id), across a restart too. |
| FXS-6 | Establish names the session id, the keepalive interval and the client's next sequence number. The venue answers EstablishmentAck (its next outbound number, the accepted keepalive) or EstablishmentReject (unnegotiated, already established, session blocked, keepalive interval out of bounds, credentials, unspecified). A keepalive outside the configured bounds is refused, not clamped. |
| FXS-7 | The same logon gates as FIX apply at Establish: an unknown or disabled session, an authentication failure or lockout, a pending cancel-all from the session's last disconnect, venue recovery, an overdue GTD expiry, quiescence. Each refuses with EstablishmentReject and the code and text of design §3.2 (FIX ends the Logon without a text). |
| FXS-8 | One connection per configured session. A second Establish for a session already established is refused (already established), and a Negotiate for it is refused (unspecified, `Session established`); the established connection is not disturbed. |
| FXS-9 | Terminate from either side ends the session's connection with a code and a text. A graceful close is FinishedSending → FinishedReceiving in each direction, then Terminate (Finished); a gap before the client's LastSeqNo gets NotApplied first; the venue writes every report it holds for the session before its FinishedSending, and stores those produced after it for the next connection. |
| FXS-10 | Each side sends a Sequence when it has sent nothing for one keepalive interval. The venue ends a connection it has heard nothing from for two of the client's keepalive intervals (Terminate, UnspecifiedError, `Keepalive lapsed`). |

### SEQ — Sequencing (client to venue: Idempotent)

| ID | Rule |
|----|------|
| SEQ-1 | Client application messages are numbered implicitly: each one is the session's next number, set by Establish or by a Sequence. |
| SEQ-2 | A number above the expected one (after a Sequence, an Establish or a FinishedSending) is a gap: the venue sends NotApplied (from, count) and continues from the new number. It does not wait for the missing messages; the client resends their content under new numbers. |
| SEQ-3 | A number at or below the highest the venue has accepted (applied, rejected, or queued by the throttle) is a duplicate: the message is not applied, and nothing is sent for it. Messages still queued when the connection ends are discarded and no longer count as accepted, and the next expected number falls back with them, so their resends are taken. The highest accepted number is kept per session across reconnects, and across a venue restart where the venue persists sessions (written after dispatch, design §3.6). |
| SEQ-4 | The idempotence of SEQ-3 is in addition to the order-level duplicate checks (duplicate ClOrdID), which are unchanged. |

### RTX — Venue to client: Recoverable, retransmission and recovery

| ID | Rule |
|----|------|
| RTX-1 | Every venue application message is numbered from 1 per session and kept for retransmission, up to the configured retention. |
| RTX-2 | RetransmitRequest (session id, from, count) is answered with Retransmission (from, count) and the messages, each marked as a retransmission, then a Sequence giving the next live number, then live traffic. Live messages are not interleaved into a retransmission. A connection writes every number in order and never skips one (design §3.4). |
| RTX-3 | A request beyond the count limit, beyond the last number sent, or for messages no longer retained gets RetransmitReject with the standard code and nothing else. A request while one is in progress gets RetransmitReject (request limit exceeded). |
| RTX-4 | A report for a session that is not connected is numbered and kept, exactly as the FIX path holds an offline session's reports (ADR 045). On re-Establish the client learns the venue's next number from EstablishmentAck and recovers the gap by retransmission. A report evicted by retention before any connection wrote it is logged (WARN) and counted. |
| RTX-5 | Recovery after a reconnect (the venue running throughout) loses and repeats nothing: every retained report produced while the client was away is delivered exactly once by number, and no client request is applied twice. |
| RTX-6 | Where the venue persists sessions (Topologies B and C), session ids, both directions' numbers and the retained messages survive a venue restart. Across it, no report is stored twice (the store records, per shard, the last journal position it holds). Inbound, the guarantee is FIX's: a request still on the sequencer's queue at a crash is lost with its number counted; the client, seeing no report for it, resends its content under a new number, which is applied once or refused by the order-level duplicate checks (design §3.6). In Topology A they live as long as the process. |

### APP — Application messages

| ID | Rule |
|----|------|
| APP-1 | The venue's SBE application schema has inbound NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest and OrderMassCancelRequest, and outbound ExecutionReport, OrderCancelReject, OrderMassCancelReport and BusinessMessageReject, each with the FIX 4.4 fields the FIX path reads or writes. |
| APP-2 | Each inbound message is equal to its FIX 4.4 counterpart: the same validation in the same order, the same command to matching, the same rejects (OrdRejReason, CxlRejReason, BusinessRejectReason and text). |
| APP-3 | Each outbound message is equal to its FIX 4.4 counterpart: the same ExecType, OrdStatus, LeavesQty, CumQty, AvgPx, LastQty, LastPx, ExecID, OrderID, ClOrdID echoes, for the same event. |
| APP-4 | Prices are signed 64-bit mantissas at the venue's exponent of −9 (ADR 046); a price is never inexact. Quantities are 64-bit integers in the venue's units. Instruments are named as on FIX: Symbol, or SecurityID with SecurityIDSource (Feature 041). Enumerations carry FIX 4.4's values and pass unknown values to the validation unchanged. Every other encoding difference is listed in design §5.3. |
| APP-5 | A template the schema does not have, on the application schema id, gets BusinessMessageReject (unsupported message type); a message on an unknown schema id or with a bad block length ends the session (Terminate, UnspecifiedError, `Decoding error`). |
| APP-6 | A client application message before Establish, or after the venue's FinishedReceiving, is not applied and ends the session. |
| APP-7 | The schema is versioned: an older client version the venue still accepts is read by SBE's rules (fields it lacks read as null); a newer one is refused at Negotiate. |
| APP-8 | A FIXP order and a FIX order share one order-id space and one ClOrdID space, so mass cancel, cancel-all, kill switch, drop copy, audit and end of day see them alike. |

### SET — Per-session settings and roles

| ID | Rule |
|----|------|
| SET-1 | A configured session is bound to FIX or FIXP by a per-session setting (default FIX). A FIXP session is refused on the FIX port and a FIX session on the binary port. The binary port differs from every other port the process binds (start-up check), and a cold spare binds it only when named active, as the FIX acceptor. |
| SET-2 | A FIXP session has the FIX session's settings with the same effect: its firm and participant, its rate limit (session and firm limits, the throttle action), cancel on disconnect, allowed role. |
| SET-3 | Cancel on disconnect fires on the same events as FIX: a lost connection, a Terminate, a lapsed keepalive. The pending cancel-all refuses the session's next Establish until confirmed, as it refuses a FIX Logon. |
| SET-4 | Roles: a FIXP session takes the order-entry role. A session configured with a role the binary schema does not carry (drop copy, RFQ dealer or requester) is refused at start-up with a message naming it (the user's decision of 2026-11-17, design §12, question 1). |
| SET-5 | Settings that do not apply to FIXP (FIX heartbeat interval, FIX dialect) are refused on a FIXP session at start-up, not ignored. |

### THR — Throttle

| ID | Rule |
|----|------|
| THR-1 | Each inbound application message is weighed and counted as its FIX counterpart (NewOrderSingle as `D`, cancel `F`, replace `G`, mass cancel `q`), against the same session and firm windows. |
| THR-2 | The throttle's actions behave as on FIX: a rejected message gets the reject its FIX counterpart gets (ExecutionReport rejected, OrderCancelReject, OrderMassCancelReport rejected, each referring to the request by its ClOrdID as FIX's do; the user's decision of 2026-11-18, T-0433) with the same text; a queued one is applied later in order, and discarded if the connection ends first (SEQ-3); a disconnect ends the session with Terminate (UnspecifiedError, `Rate limit exceeded`). |

### PERF — Performance

| ID | Rule |
|----|------|
| PERF-1 | Framing, session handling, decoding and encoding on the binary path allocate nothing per message in the steady state. |
| PERF-2 | A benchmark measures order-to-acknowledgement latency (p50, p99, p99.9, max) and sustained throughput for FIX 4.4 and FIXP/SBE on the same machine, topology, order mix and rate, and its results are recorded in design.md §11. |

### TST — Test

| ID | Rule |
|----|------|
| TST-1 | A system test drives the venue over the wire with a FIXP/SBE client built independently of the venue's own codec, through negotiate, establish, orders, a reconnect with retransmission, and terminate. |
| TST-2 | Parity tests compare FIX and FIXP field by field (APP-2, APP-3): at unit level, each request and report through both protocols' views and the shared core (T-0433); at system level, the same request sequences over both against a running venue (T-0449). |

---

## Acceptance criteria

Each criterion is carried by one task (see `_index.md`).

| Criterion | Rules | Task |
|-----------|-------|------|
| The seams a second protocol plugs into (session sink, logon gates, the throttle's queued request), FIX unchanged | — | T-0438 |
| The session schema and codec, SOFH framing, the message stores and the per-session FIXP state | FXS-2, FXS-5, RTX-1, RTX-4, RTX-6 (stores) | T-0432 |
| FIXP negotiate, establish, sequence, retransmit and terminate, with recovery after a reconnect | FXS, SEQ, RTX | T-0442 |
| Per-session settings as the FIX acceptor has them: throttle, cancel on disconnect, roles; the FIXP session sink | SET-2, SET-3, THR, RTX-4, RTX-6 (sink) | T-0443 |
| | SET-1, SET-4, SET-5 | T-0439 |
| SBE messages for new order, cancel, replace, mass cancel and execution reports, equal to the FIX 4.4 flow | APP, TST-2 (unit) | T-0433 |
| The binary path's framing and codecs allocate nothing per message | PERF-1 | T-0433 |
| A latency and throughput benchmark against FIX 4.4 on the same machine, recorded in the design | PERF-2 | T-0450, T-0457 |
| A system test with a standard FIXP/SBE client | TST-1 | T-0434 |
| The system-level parity test | TST-2 (system) | T-0449 |
| Feature docs and api-contracts describe it; RELEASES.md "Unreleased" | — | T-0438, T-0432, T-0442, T-0443, T-0439, T-0433, T-0434, T-0449, T-0450 |
