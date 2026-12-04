# ADR 050 — Binary order entry is standard FIXP with the venue's SBE schema, implemented by the venue on a shared order-entry core

**Status:** Accepted (2026-11-17, T-0409, Feature 042; the user accepted the venue's own FIXP over
Artio's B3 Binary Entrypoint and a fork of Artio at the design review). The split of the feature into
a design and three implementation tasks (#432, #433, #434), that the design chooses between Artio's
FIXP and the venue's own, order entry as FIXP's only role (decision 6), and the follow-ups #435,
#436 and #437 were also the user's decisions of 2026-11-17.

## Context

Order entry is FIX 4.4 tag-value over TCP only (Artio). The simulator's NYSE connectivity plan
(2026-11-17) sets the rule: the market implements published standards, functional and fast on their
own; venue protocols such as NYSE Pillar's are plugins on the same facilities (#414). The binary
standard is the FIX Trading Community's: a FIXP session (FIX Performance Session Layer 1.1) framed by
the Simple Open Framing Header, carrying SBE application messages, as CME's iLink 3 uses it.

What Artio 0.177 (the venue's FIX engine) offers for FIXP, read from its jars and sources:

- One FIXP acceptor: **B3 Binary Entrypoint** (`BINARY_ENTRYPOINT`). iLink 3 is initiator-only and its
  schema is not distributed. The protocol type is a closed generated enum, and the factory that
  builds a protocol is a hard-coded switch.
- The BE acceptor decodes B3's session messages with B3's codecs and disconnects any template id
  that is not in B3's schema; throttle rejects and the archive printer read B3's layouts. A venue
  schema would have to reuse B3's ids and layouts.
- An engine that accepts FIXP accepts nothing else: a second engine (port, log directory, streams)
  beside the FIX one.
- B3 BE differs from the standard: a `uint32` session id plus a session version, not a UUID; the
  client's flow fixed to Idempotent by a constant; cancel-on-disconnect and firm fields in the
  session messages. B3's schema file ships with no licence header.
- What the engine would give: archived messages, retransmission (not interleaved), reconnect
  recovery, throttle, cancel on disconnect, slow-consumer disconnect.

The order-entry path's own seam (Feature 040): requests are decoded into protocol-neutral views,
and everything after them (validation, order contexts, commands, dispatch) and the report views
before encoding are protocol-neutral. Their entry points take FIX bytes and an Artio session, and
the outbound poller is typed to Artio sessions.

## Decision

1. **The venue implements FIXP 1.1 itself**, as the standard publishes it (UUID session ids,
   Negotiate and Establish, client Idempotent, venue Recoverable, Sequence keepalive, retransmission,
   FinishedSending/FinishedReceiving, Terminate), with SOFH framing and the published FIXP SBE
   session schema.
2. **The application messages are the venue's own SBE schema** (id 300), field for field the FIX 4.4
   messages the FIX path reads and writes, one ExecutionReport for every ExecType as in FIX 4.4.
3. **Both protocols share one order-entry core.** The translator gets an entry that takes request
   views (plus the session's identity, the reject echo and a reject sink); the outbound poller hands
   report views to a per-session sink of either protocol. Equality with FIX 4.4 holds because the
   same code produces both outcomes, and parity tests check it.
4. **The binary acceptor runs on the order-entry library poller's thread** (its duty cycle polls the
   FIX library, then the binary acceptor), so the order-context store keeps its single mutator. It is
   also the only writer to the binary sockets: the outbound poller only appends reports to the
   session's store, under the session's lock, and each connection writes from the store at its
   cursor, every number once and in order, so FIXP's implicit numbering always holds and a slow client
   holds up no one.
5. **Each FIXP session keeps a message store** for retransmission: in memory in Topology A, a
   memory-mapped file under the session persistence path in B and C. Reports for a disconnected
   session are numbered and stored (ADR 045's rule); one evicted by retention before it was ever
   written is logged and counted. The store records, per shard, the last journal position it holds,
   so a restart's catch-up stores no report twice. Inbound, the highest accepted number is persisted
   after dispatch, which gives FIX's guarantee across a crash: a request still on the sequencer's
   queue is lost with its number counted, and the client resends its content under a new number
   (Feature 042 design §3.6).
6. **A configured session is bound to FIX or FIXP by a per-session setting** and keeps its other
   settings (firm, participant, rate limits, cancel on disconnect); a FIXP client names it by its
   client CompID in the Negotiate's credentials. FIXP carries the order-entry role only in this
   feature, and the venue uses only the standard session schema's codes.

## Rejected

- **B3 Binary Entrypoint as the venue's binary protocol** (Artio's acceptor, wholesale). B3's
  protocol is a venue protocol, which the plan puts in a plugin; it is not the standard (session id
  and flow differ); the venue would take B3's message set and its evolution as its contract; the
  licence of B3's schema file is unstated. It remains a candidate plugin on #414's interface.
- **Extending or forking Artio** with a standard FIXP protocol type. The enum, factory, contexts,
  parsers and sequence indexer would all change: a maintained fork of a dependency the venue
  otherwise takes as released, for a session layer smaller than the fork.
- **A second order-entry path** with its own validation and context handling for SBE. Equality with
  FIX would be kept by hand in two places; it would drift.
- **A separate thread for the binary acceptor.** It would make the order-context store
  multi-writer, or need a hand-off queue in front of it, on the order path.
- **Writing reports to the socket from the outbound poller.** A report the socket did not take would
  either block the poller (which serves every session) or be skipped on the wire, breaking FIXP's
  implicit numbering.
- **Per-ExecType report templates** (B3, iLink 3). Smaller messages, but the event-to-fields mapping
  would no longer be the FIX path's. T-0450's benchmark (Feature 042 design §11) measures the one
  template against FIX, not per-ExecType templates, so whether they would pay is still unmeasured.

## Consequences

- The venue owns a FIXP session layer: state machine, sequencing, store, retransmission, keepalive.
  Its tests are the venue's (T-0432); Artio's are not available to it.
- The order-entry core's entry points and the outbound poller change shape (views and sinks); the
  FIX path's behaviour does not, and its tests guard that.
- #414's binary plugins reuse the FIXP layer's transport, sequencing, store and throttle, supplying
  their framing, codec and session messages.
- FIXP sessions are not taken over on a session host's loss (ADR 043 covers FIX only); that needs
  the store replicated (T-0435).
  *(Changed by T-0513, [ADR 056](056-gateways-read-state-back.md), section 5: ADR 043's mechanism is
  removed. On a matching cluster a FIXP session follows the rule of a FIX session at a gateway's
  start or takeover: its store is not continued, its client negotiates again, and at the read-back
  each configured FIXP session's store is given the session's report tail from an aggregation
  replica, so it holds what the gateway before may not have delivered. On a running gateway a FIXP
  session keeps its store, as decided here. Exact continuity of FIXP sequence numbers across a
  gateway's loss is a later task. Not tested over the wire.)*
- Drop copy and RFQ over SBE are not in this feature (Feature 042 design §12); SecurityStatus over
  SBE is T-0436, and an allocation-free shared order-entry core T-0437.
