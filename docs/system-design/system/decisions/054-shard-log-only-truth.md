# ADR 054 — Each shard's replicated log is the only truth: gateways hold copies, and everything else is made from the log and its output

**Status:** Accepted by the user (chosen 2026-12-01; approved to go on after T-0519's measurements,
2026-12-01). **Built in part:** steps 0 to 2, step 3 except the takeover request (T-0547), and
step 4, with the deciding replica's lease (T-0588, ADR 060), and step 5: venue commands and `CLOSE_DAY`
(T-0523, [ADR 061](061-venue-commands-and-close-day.md)) and settlement from the output (T-0599,
[ADR 062](062-settlement-from-the-output.md)), and step 6: audit and the event feed from the output (T-0524,
[ADR 063](063-consumers-read-the-output.md)) and drop copy from the output (T-0606,
[ADR 064](064-drop-copy-from-the-output.md)), and step 7's first parts: the RFQ engine replayable
([ADR 065](065-rfq-engine-replayable.md)), RFQ on a cluster of its own ([ADR 066](066-rfq-on-a-cluster.md)) and its
consumers on its output ([ADR 067](067-rfq-consumers-read-the-output.md)). It
is built in steps, each a task of its own (below), and until a step
merges the ADRs it changes describe the venue as it is. No release is made from `master` until it is
built (the user, 2026-12-02). The number 053 is left unused: an unmerged branch of T-0493 used it.

The review that led here, with today's system, the alternatives, the hard cases on paper and the
design review, is [`docs/reviews/T-0514-architecture-review.md`](../../../reviews/T-0514-architecture-review.md)
(T-0514, #514). This ADR is the decision; the review is its reasoning and its detail.

## Context

The venue's state is held in many stores: the command log, the event log, transport queues, the RFQ
journal, the order-context log, the session journal (removed since, by T-0513), the audit store,
the feed's checkpoints and the end-of-day ledger. Each is written at a different time, and nothing makes them agree. Each review of
a change found new cases of a crash or a pause between two writes (T-0493 stopped on them). T-0514
found that the cases come from five choices in the overall design, and above all from one: the
session process is a second state machine that decides, is not replicated, and is only partly saved.

The matching engine is not one of those choices, and it does not change: one thread for each
instrument, nothing allocated after warm-up, and only matching data and logic in the engine, its
thread and its process.

## Decision

1. **A shard's replicated log is the only truth** (the cluster of [ADR 041](041-aeron-cluster-matching.md),
   unchanged). Every accepted request is one entry in it. A new order's entry holds the matching
   command and a **client block**: the order as the client sent it. The engine decodes only the
   command. The client block in the entry is the user's working assumption "for now".
2. **Output has an identity that never repeats:** `(log incarnation, shard, command number, n)`, with
   the log position of its entry. The incarnation is a random id written as the log's first entry,
   and as the fork entry of a restored log. Fill, trade, execution and audit ids come from it. Order
   ids and participant ids across several gateways are open (the review's section 13).
   Each member records the output on disk, off the matching thread, and the service never waits for
   the recorder.
3. **Decisions about a request are made in two places only:** a gateway, before the log, and the
   engine, in log order. The one other decision is what a breach of a firm-wide limit does, which
   one deciding replica for each firm takes.
4. **An aggregation cluster reads every shard's output.** It keeps each client order's record and
   the totals for risk limits, and publishes the totals to the gateways. Its checkpoints are a store.
5. **A gateway (a session process) holds copies and no truths,** so there can be many. When it
   starts or takes over, it fences the old one in each shard, reads its state back, and reads on
   from the output. The order-context log, the session journal and the spare's replay go. A FIX
   session resumes as in [ADR 043](043-order-entry-session-replication.md), with reports sent again
   from the output.
   *([ADR 056](056-gateways-read-state-back.md) designs this step and changes its last sentence: a
   session does not resume its sequence numbers after its gateway is lost. It starts again at 1,
   and the reports that it may have missed are sent again, marked `PossResend=Y`, at a Logon that
   asks for the reset. There are no session marks. **Step 3 is built except the takeover request:**
   the fence and what the log and the replica hold (T-0543), and the read-back at every start and
   takeover, the reset at Logon and the removal of the session journal and the spare's replay
   (T-0513). The takeover as one request (ADR 056, section 6) is T-0547: until then a takeover
   goes through the binding as before, one record with the active host's name. The order-context
   log stays in Topologies B and C until step 9.)*
6. **A breach of a firm-wide limit** does what that limit's list of levels says (alert, throttle,
   reject new orders, reject and cancel all, halt), so the venue can be set to behave as real
   venues do. The totals a gateway admits against have a largest allowed age.
7. **A command for several shards carries an id, and a repeat changes nothing.** Its sender sends
   it to each shard until that shard's output reports it. End of day is one such command, and
   settlement reads the output between two day closes.
8. **RFQ has a cluster and a log of its own.** An instrument trades on the book or by RFQ at one
   time, never both (the user's business rule); a change of phase is a handoff between the two logs.
9. **An instrument moves between shards only while it is not trading.** After a shard is lost, its
   instruments are loaded from a surviving log, once an operator has retired the lost log's
   incarnation with proof that its members are stopped. This reverses ADR 041's live move.
10. **Every persistent deployment uses the cluster log,** with one member or with three. Topology A
    stays in memory. A second region (Topology E) is out of scope for now.
11. **The venue runs 24/7, and is upgraded while it trades,** one process at a time: a shard's new
    behaviour is switched on by a log entry, and a gateway's sessions are handed over, not dropped.
    This holds from 1.0.0. Before then, a change of format needs a stop.

## The steps

| Step | Task | What |
|---|---|---|
| 0 | T-0519 (done) | The cost of the changes on the order path, and the snapshot pause, on the development laptop |
| 1 | T-0511 (done), T-0533 (done) | The identity with a log incarnation (T-0511), and the output on disk (T-0533). Split in two by the user, 2026-12-02. Built: ADR 041, "The output's identity and the log incarnation" and "The output on disk" |
| 2 | T-0520 (done), T-0539 (done) | The client block in the entry (T-0520), and the aggregation cluster's order records (T-0539). Split in two by the user, 2026-12-02. Built: ADR 041, "The client block in the log entry", and [ADR 055](055-aggregation-order-records.md) |
| 3 | T-0543 (done), T-0513 (done), T-0547 | Gateways read their state back. Split in two by the user, 2026-12-03, and the takeover request split off the same day. Built: [ADR 056](056-gateways-read-state-back.md), sections 1 to 3 (T-0543) and 4, 5 and 7 (T-0513). Open: the takeover as one request, section 6 (T-0547) |
| 4 | T-0522 (done), T-0584 (done), T-0587 (done), T-0588 (done) | Several gateways, the totals, and the breach levels. Step 4b split in three by the user, 2026-12-05. Built: [ADR 057](057-several-gateways.md) (T-0522), [ADR 058](058-published-totals.md), the published totals (T-0584), [ADR 059](059-breach-levels.md), the breach levels and blocks from the log (T-0587), and [ADR 060](060-deciding-replica-lease.md), the deciding replica's lease and its fence in each shard (T-0588) |
| 5 | T-0523 (done), T-0599 (done) | `CLOSE_DAY` as one command, and settlement from the output. Split in two by the user, 2026-12-06. Built: [ADR 061](061-venue-commands-and-close-day.md), venue commands with an id and `CLOSE_DAY` with the date in each shard (T-0523); [ADR 062](062-settlement-from-the-output.md), settlement from each shard's output between its own closes, read from the shard's recording on a cluster, with no settlement cuts (T-0599) |
| 6 | T-0524 (done), T-0606 (done) | Audit, the feed and Kafka on the new identity; drop copy. Split in two by the user, 2026-12-06. Built: [ADR 063](063-consumers-read-the-output.md), audit and the event feed read each shard's recorded output, the reader rules, the output's retention (T-0524); [ADR 064](064-drop-copy-from-the-output.md), drop copy as a role of its own, partitioned by firm, reading every shard's output, with a window of reports and recovery by a trade-capture subscription (T-0606) |
| 7 | T-0310 (done), T-0616 (done), T-0614 (done), T-0617 (done), T-0613 | RFQ on a cluster of its own. Split by the user, 2026-12-07 and 2026-12-08: the engine replayable from its log (T-0310, [ADR 065](065-rfq-engine-replayable.md), built), the shard generic (T-0616, built), RFQ on a cluster (T-0614, [ADR 066](066-rfq-on-a-cluster.md), built), its consumers on its output (T-0617, [ADR 067](067-rfq-consumers-read-the-output.md), built), the handoff at a phase change (T-0613) |
| 8 | T-0525 | Moves at rest, and after a shard is lost |
| 9 | T-0526 | The other persistent paths are retired |
| | T-0521 | A snapshot that does not stop the matching service |
| | T-0530, T-0531 | Upgrades while trading: a shard, and a gateway |
| | T-0490, T-0527 | A marker and an incarnation on each store; the side as sent |
| | T-0534, T-0537 | Through the log: the admin collar change; busts and corrections (split from T-0511 by the user, 2026-12-02) |
| | T-0541 | A replace that self-match prevention cancels (an engine fault that T-0539's design review found) |
| | T-0535, T-0536 | A wider trade number; a number of its own for each correction (both with step 6) |

## Consequences

- **Removed, as the steps merge:** the command and event logs and venue snapshots of Topologies B
  and C, the channel queues, the order-context log, the session journal (removed: T-0513), RFQ's
  Chronicle logs, the
  saved end-of-day date and settlement cuts (both removed: T-0523, T-0599), the matching lease and standby, and
  the live move.
- **New stores:** the aggregation cluster's checkpoints (built: ADR 055), and RFQ's cluster log.
- **A gateway on a matching cluster depends on an aggregation replica** (built: ADR 056): to
  start, to take over, and for a Logon with reports waiting.
- **Eleven special rules remain** (R1 to R11 in the review's section 7). Each counts against the
  design. Among them: a report that may have been sent before a gateway was lost is sent again,
  marked `PossResend=Y`; a firm with sessions on several gateways can pass a firm-wide limit by
  what was sent while the totals were behind; a shard that has lost its majority is declared dead
  by an operator, and entries that only its lost members had are lost.
- **Not solved:** a command that fails part-way (T-0213 and the user's decision that a failed cut
  stops the shard stay).
- **A snapshot stops the matching service** (an open problem, today too; T-0521). Until it is
  solved, a venue that runs 24/7 pauses at each snapshot.
- **The upgrade from today's formats to this design's needs a stop** (the review's section 9). Old
  stores are refused, never misread, and open orders are not carried over.
- **The fault of T-0518** (old commands applied again after a restart) stays in `master` until
  step 9 (the user, 2026-12-02).
- **Other ADRs change as the steps merge:** 001 (session data and the matching payload), 005, 010,
  011, 013, 020, 022, 025 (one session process), 026, 027 (the topologies), 028 and 041 (the live
  move, the output in memory), 037, 040 (end of day), 043, 044, 045 (the outbound event journal),
  048 and 049 (RFQ's logs) and 052. Each carries a note that points here and names its step. The
  list comes from reading each ADR for what the steps remove; a step's design checks it again. The
  constitution's lines
  that change are decided by the user in the step that changes them.

## What is measured, and what is not

T-0519, on the development laptop, the matching hop only
([`performance-targets.md`](../performance-targets.md)): the client block, the recorded output and
the log position together cost 1–3 µs at p50 and 130–430 µs at p99.9 at 5,000 orders/s with
busy-spinning threads; at p99 the runs overlap. A snapshot stops acknowledgements for about 300 ms
at 1,000,000 resting orders today, and for 15–26 ms when only the followers write the state, which
is a spike and not built.

**Not measured:** the production target (p99 under 500 µs, end to end). The production hardware is
not available, and ADR 041's latency gate on it stays open. Of decisions 1 and 2, only the cost on
the order path was measured, in a spike. Nothing of decisions 3 to 11 has been run; the review marks
what was run, read and worked out on paper.

## Rejected

- **Client and firm state in a replicated state machine of its own** (the review's architecture 2):
  a second consensus round on the order path.
- **One order of commands for the whole venue:** it ends scaling by shard.
- **Client data and rules in the matching engine,** or in its thread or process: against the
  engine's constraints, above.
- **Fixing today's stores case by case** (T-0493's way): each review round found new cases.
