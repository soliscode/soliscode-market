# ADR 058 — The published totals: a replica keeps each gateway's share of the firm-wide totals, and a gateway checks against the other gateways' shares

**Status:** Accepted and built (T-0584, the first part of step 4b of
[ADR 054](054-shard-log-only-truth.md); 2026-12-05). "As built", at the end, says where the building departed
from the text. Reviewed before it was built: the stand-in eight rounds,
Codex three passes; after the third the user chose the stand-in's check alone ("Stand-in's
approval, build"). The user split step 4b in three on 2026-12-05 ("Split into three"): this ADR is the totals,
their publication and the gateways' copies; the breach levels are T-0587, and the deciding replica's
lease is T-0588. The user's decisions are marked *(user)*. Everything else was decided here without
asking (the user's rule: take the safest option and report it), and is listed under "The choices".

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): each replica also reads RFQ's output and counts every RFQ trade leg under RFQ's own producer slot (producer 0, with its own source slot for daily volumes), its place in the checkpoint (format 8). RFQ's slot is left out of the publications and the read-back answers, so a gateway keeps counting RFQ legs itself, as before.

## Context

- **ADR 054, decisions 4, 5 and 7:** the aggregation cluster keeps the totals (positions and daily
  volumes by account and instrument, each firm's open exposure and resting-order count) and
  publishes them, each publication naming the place of every shard that it covers; a gateway's view
  is exact for its own sessions, and behind only for what other gateways sent since the
  publication (R6); totals have a largest allowed age (R11).
- **What runs today** (read on 2026-12-05):
  - The rules that cross a session are checked in `PreTradeValidator` from stores of the gateway's
    own process: **N-2F** (a firm's open exposure, `FirmOpenOrderTracker`), **R-2**'s firm layer
    (a firm's resting orders, `RestingOrderCounts`), **N-3** (position by account and instrument,
    `PositionStore`) and **N-4** (daily volume by account and instrument, `DailyVolumeStore`). An
    account is not a session's: two sessions, on two gateways, can trade for one account.
  - Per-session rules (N-2, R-2's session layer, rate limits) are exact on a gateway, since a
    session is on one gateway (ADR 057, section 5).
  - **On a cluster a gateway drops every other producer's event** (ADR 057, section 4), so each of
    these stores counts only the gateway's own sessions. With two gateways, a firm can hold twice
    its firm-wide limit, and an account twice its position limit.
  - **A gateway's read-back** (ADR 056) seeds its sessions' orders, open exposure and resting
    counts, but not positions or daily volumes: those start at 0 at every start of a gateway
    (`market.risk.persist` is bound and nothing reads it).
  - `FirmPositionStore` and `FirmDailyVolumeStore` exist and nothing in the main code uses them.
    No rule limits a firm's position or daily volume.

## Decision

### 1. What a new order's block carries in addition

The replica must count exactly what each gateway's own stores count, and it has no reference
data. So the gateway writes into the client block what it counted (ClientBlock version 3):

- **`firmCounted`:** the value that the gateway's firm tracker (`FirmOpenOrderTracker`) holds for
  the order, 0 if the firm-wide limit did not resolve above 0. It is not `counted`, which is the
  session tracker's (ADR 056, section 2), set only when a session limit resolves.
- **`restingCounted`:** 1 if the order was counted in the firm layer of `RestingOrderCounts`, else 0.
- **The notional basis** that the gateway applies to the instrument's fills (the price basis and
  the multiplier, Rule NV-1), as it stood when the order was checked.

A replace's block carries the same three, as they are after the replace. A suspended order's
block carries them too: the live path counts a suspended order (it is checked before it is
suspended).

### 2. A replica keeps the totals, split by producer

- **A replica keeps four tables,** all made from what it reads, in its state and its checkpoints:

  | Table | Key | Values | From |
  |---|---|---|---|
  | Open exposure | firm, producer | the sum of `firmCounted` of each open record | the record's block; a replace's block replaces it; the record's end takes it away |
  | Resting orders | firm, producer | the sum of `restingCounted` of each open record | the same records |
  | Positions | account, instrument, producer | quantity bought, quantity sold | each fill of an order with a record, by the order's side |
  | Daily volumes | account, instrument, producer, shard | quantity, notional | the same fills, the notional on the block's basis; a shard's rows set to 0 at that shard's end-of-day cut |

- **Why by producer:** a gateway counts its own sessions exactly in its own stores, as today. It
  needs from the replica only **the other gateways' shares**. With the producer in the key, it
  adds the other producers' rows to its own count, and never counts its own sessions twice. No
  ledger of "what I sent after the publication" is needed.
- **Why daily volumes by shard too:** the shard is the one whose output carried the fill. Each
  shard's rows are reset at that shard's own cut, so the table does not depend on how a replica
  interleaves the shards (an instrument's fills can come from two shards after a move on a
  one-gateway cluster). A gateway sums a key's rows over the shards.
- **The firm, account, side, values and producer** come from the order's record (its block and its
  origin), never from the reports: a resting order's fill carries no block. A fill of an order
  without a record (older than the replica's first record, ADR 055 section 9) is counted with the
  reports passed by, and is not in the totals; such a replica is marked incomplete already.
- **A bust or a correction changes no total,** as the gateway's own `PositionFillHandler` counts
  fills only. Both change with T-0537.
- **A moved instrument** (ADR 055 section 6): its records end, so its exposure and resting counts
  leave the totals; its positions and daily volumes stay. Until T-0525.
- **The tables are a function of what was read,** as the records are (ADR 055 section 1), held in
  maps ordered by their keys. Two replicas that have read every shard to the same record hold the
  same tables, and the same checkpoint file, byte for byte. The checkpoint's format is raised to 4.
- **Notional and overflow** follow Rule NV-1: the values saturate, as the gateway's do. A runtime
  change of an instrument's basis reaches a replica's notional with the next order checked under
  it; the gateway's own store applies it to the next fill. The difference lasts as long as the
  orders checked before the change stay open, and is stated, not removed.

### 3. A replica publishes them

- **A gateway subscribes** by a request on the replica's gateway endpoint (ADR 056's protocol, a
  new ask, `ASK_TOTALS`), naming its producer id and the channel and stream to publish to, and
  whether it asks for a whole publication. The request is sent again every second; a subscription
  not renewed for 5 seconds ends. The subscriptions and the publications are served by a thread of
  their own, not the read-back server's, so that a large read-back answer does not hold totals up.
- **A publication** carries:
  - a heading: the protocol's version, the replica's start id (random, at each start), **a
    sequence number of the subscription's own** (1, 2, …), whether it is **whole** or **the
    changes**, and for each shard the place it covers (the record's number and incarnation);
  - rows, each with its key and its values as they are (never a difference), **without the
    subscriber's own producer**. A row that changed to 0, or left its table, is sent with its
    values at 0.
- **When:** each `market.aggregation.totals-interval` (default 10 ms), a publication of **the
  changes** since the last (a heading alone if nothing changed, so that a gap is seen within one
  interval); a **whole** one to a new subscriber and to one that asks for it.
- **A whole publication** is written from the tables on the applying thread, between two records,
  into a buffer of its own, and sent from the publishing thread in messages of at most 32 KiB that
  share its sequence number and say how many there are. The publishing thread serves each subscription on
  its own, with an Aeron publication of its own: a refused offer leaves that subscription's next
  message pending, and the thread goes on to the others. A whole publication's messages are offered
  until taken, for at most that subscription's 5 seconds; the
  subscription's publications of changes wait behind it (they are made, and sent in order, once it
  is through). A new whole publication for the subscription is built only after the last one was
  sent whole or given up. Its cost grows with the tables (rows that have ever traded, about 40
  bytes each); it is paid at a subscription and after a gap only, and is measured (below).
- **A refused send of changes** (back pressure, or no subscriber connected): that publication is
  dropped, and the subscription's next one is whole. A whole publication given up after 5 seconds
  ends the subscription; the gateway subscribes again.
- **A replica that is not ready** (ADR 055, section 10) publishes nothing. An incomplete one
  publishes; a gateway takes it only under the read-back's own rule
  (`market.session.read-back.allow-incomplete`).
- **Equal places, equal publications:** the rows of a whole publication at a set of places are a
  function of the tables, written in the order of their keys. A test compares two replicas' whole
  publications at the same places, byte for byte (the heading's start id and number aside).

### 4. A gateway holds a copy of the others' shares

- **Which replica:** the one that the read-back chose (ADR 056, section 4); if it stops publishing
  for 5 seconds, the gateway subscribes to the next ready replica, and asks for a whole publication.
- **The copy** is built on a thread of its own (the totals thread), from a whole publication and
  then the changes, applied in sequence. A gap in the sequence, or another start id, drops the copy
  and asks at once for a whole publication.
- **What the rules read:** for each firm, the sum over the other producers of open exposure and of
  resting orders; for each account and instrument, the sum over the other producers (and shards)
  of the quantities bought and sold and of the daily quantity and notional. After each publication
  the totals thread writes these sums into primitive-keyed tables that the order-entry thread reads
  without a lock: each key's values (bought and sold together, or quantity and notional together)
  are one immutable record, swapped in with release semantics, so a rule never mixes two
  publications' values of one key (the totals thread allocates; the order-entry thread does not). **The order path takes no new lock,
  waits for nothing and allocates nothing new:** it reads one value more for each rule.
- **The rules** add that value to the gateway's own count:
  - N-2F: own firm exposure (+ this order) + the others' ≤ the firm's limit;
  - R-2, firm layer: own firm resting orders + 1 + the others' ≤ the limit;
  - N-3: own position + the others' within the account's limits;
  - N-4: own daily volume + the others' within the account's limits.
  What a breach does is today's: the order is rejected (`EXCEEDS_LIMIT`). The breach levels are
  T-0587.
- **The gateway's own share is exact,** with what it sent that is not in the output yet: open
  exposure and resting orders are counted at the check, as today. **The read-back now seeds all
  of it** (ADR 056, section 4), at the place that the replica answers at (the gateway drops the
  events up to that place): the firm tracker from each open order's `firmCounted` and the firm layer
  of the resting counts from its `restingCounted` (suspended orders included in both, as the live
  path counts them), and the positions and daily volumes from the replica's
  rows of the gateway's own producer, which its answer now carries. Its own share then holds across
  a restart or a takeover, for orders and fills that are in the shards' logs.
- **The end of day:** a gateway sets its own daily volumes to 0 at the cut, as today (ADR 057,
  section 5). The others' daily volumes for a shard go to 0 when a publication covers that shard's
  cut. Until then the gateway counts yesterday's: a stricter check, for the time between the first
  cut that the gateway sees and the publication that covers that shard's cut.
  A gateway that restarts between two shards' cuts loses its own fills of the later shard between them at its next cut (T-0590).
- **One gateway** (`market.session.gateways` = 1): there is no other producer. The gateway takes no
  copy, does not subscribe, and the age rule (section 5) does not apply: the rules are today's,
  with the own share now read back.
- **Not on a cluster** (Topology A, and the B and C command log): no replica, no copy; the rules
  are today's.

### 5. Age (R11)

The age is meant to bound how long the copy has been missing what the shards hold after the
publication's places. Without a clock shared between hosts, the gateway cannot know when a shard
committed its next record after a place; it takes the earliest moment at which it has evidence that
the shard was past the place, on its own monotonic clock (`System.nanoTime`). **The evidence is tied
to the place that the accepted publication covers**, never to how far the gateway itself has read,
so a gateway whose own reader catches up does not make an old copy look fresh.

- **Two kinds of evidence, for a shard and the place `P` of the copy's last accepted publication:**
  - **Arrival:** the poller's thread notes when each record of the shard reached it, before it drops
    another producer's event, by time and not by record: for each millisecond slot of the last
    4,096 (about 4 s), the highest record number that reached it in that slot, and the highest
    record of the last slot to leave the window. The evidence is the start of the first slot whose
    highest record is after `P`. **A place before the highest record of the last slot to leave the
    window is stale** (the slots cover 4 times the largest allowed `max-age`, which is 1 s at most),
    so this holds at any rate of records.
  - **This gateway's own entries,** kept by send time too, apart from the command transport's
    outbox (which still frees a slot at each acknowledgement and is not changed): for each shard,
    4,096 slots of 1 ms, each holding the last request number sent in it and the highest output
    record named by the acknowledgements of its requests. Each acknowledgement (on the cluster's
    egress) carries the number of the shard's last output record when it was answered
    (`ClusterProtocol`'s egress). **Only an acknowledgement that advances the transport's
    acknowledged watermark covers requests** (whatever the entry's outcome otherwise: a duplicate's
    or a refusal's counts); a `GAP` answer, which makes the transport send again from the gap and
    leaves the watermark where it is, covers nothing. Acknowledgements are cumulative, so a request
    acknowledged without an ack of its own takes the record of the ack that covers it (a larger
    number: the safe side). A send's slot is written in the send, under the transport's
    existing lock, where its request number is given, so slots follow request numbers with several
    sending threads. The evidence is the start of the oldest slot that is **not wholly
    acknowledged, or whose highest acknowledged record is after `P`**: either the shard has not
    answered a request of it, or it had gone past `P` when it answered. As for arrival, **a place
    before the highest record of the last slot to leave the window is stale**. What leaves the window
    is folded into one summary for the shard: the highest request number that has left it, and,
    once a watermark-advancing acknowledgement covers that request, the record it names. **While
    the summary's request is not covered, or its record is after `P`, the copy is stale**; it
    becomes fresh again only when it is covered and a publication's place reaches its record. The memory does
    not grow with the rate of sends; nothing here ever holds a send up.
- **A shard's lag** is `now −` the earlier of the two times, or 0 if there is neither (no record
  after `P` has reached the gateway and every entry it sent was answered at or before `P`).
- **An idle gateway still has evidence:** on a cluster with more than one gateway, the gateway sends
  an alive entry (ADR 056, section 2) to each shard whenever it has sent nothing to it for the
  smaller of `market.session.alive-interval` (ADR 056's, 10 s by default) and a quarter of `max-age`.
  In that mode this replaces ADR 056's interval; with one gateway ADR 056's applies unchanged. A shard that commits a record after `P` at time `C` therefore answers an entry of
  this gateway sent no later than `C` plus a quarter of `max-age`, with a record after `P`; and a
  shard whose acknowledgements and output both stall leaves that entry unanswered. Either way the
  lag counts from no later than `C + max-age/4`. **The measured age understates the true age by at
  most a quarter of `max-age`** (plus an acknowledgement's transit), and section 6 counts it.
- **Silence:** the time since the last publication that the gateway accepted (whole and complete,
  or the next changes in sequence). A replica publishes a heading every interval, so silence past
  `max-age` means the copy is not being kept, whatever the shards show. (The 5 seconds after which
  the gateway changes replica are a separate matter.)
- **The copy's age** is the larger of the silence and the largest lag over the shards. The poller's,
  the egress's and the totals threads publish each shard's evidence times; the order-entry thread
  computes the age at the check with its own clock, one clock read and a few volatile reads, with
  no allocation. **A gateway with no copy** (none yet, or dropped) has an infinite age.
- **Past `market.session.firm-totals.max-age`** (default 1 s), what the gateway does is
  `market.session.firm-totals.when-stale`:
  - `reject` (the default): an order is rejected, with a text that names the reason ("Firm-wide
    totals are older than the bound"), when it **adds exposure** and one of these applies with a
    limit resolved above 0:
    - N-2F or R-2's firm layer, for a firm that has a session assigned to another gateway in
      reference data (a firm whose sessions are all on this gateway is counted exactly);
    - N-3 or N-4, for any account (an account is not a firm's: any session on any gateway may
      trade it).
    An order **adds exposure** if it is new, or a replace that raises the quantity or the counted
    value. A cancel, and a replace that raises neither, go through. An order for which none of the
    four rules resolves a limit is not affected.
  - `continue`: the order is checked against the copy as it is (with no copy, against 0 for the
    others).
- **Reported:** a gauge of the copy's age, a gauge 0 or 1 for "stale", a counter of the orders
  rejected for it, and one log line at each change between fresh and stale.

### 6. The overshoot (R6)

What stale totals add is bounded, not what a rule allows by its own nature:

- **N-2F and R-2's firm layer count orders at admission.** A firm traded from several gateways can
  pass such a limit by what the other gateways admitted that this gateway's copy does not yet hold:
  with `reject`, at most what they admitted in `max-age` and a quarter (section 5's understatement),
  plus the time their entries take to reach the shard's log and be acknowledged. The limit's action (today's reject) applies to the next order
  on every gateway once its copy holds the excess. The test measures this overshoot.
- **N-3 and N-4 count fills,** today as before: an order is checked against the position or volume
  that has filled, not against open orders, so resting orders that all fill later can pass the
  limit with any copy, fresh or not (that is the rule as Feature 004 states it, on one gateway too).
  What stale totals add is only that the filled position or volume seen at a check misses the other
  gateways' fills of the copy's age (bounded as above). The test measures that difference, not a
  total overshoot. A reservation of open orders against position limits is not in this task.

## Settings

| Setting | Default | What |
|---|---|---|
| `market.aggregation.totals-interval` | 10 ms | A replica's publication of changes, this often |
| `market.session.firm-totals.max-age` | 1 s | The largest age of a gateway's copy before `when-stale` applies; 10 ms to 1 s, refused at start outside it; it should be several times the replicas' `totals-interval` (another process's setting, so not checked) |
| `market.session.firm-totals.when-stale` | `reject` | `reject` or `continue` |

## What a client sees

On a cluster with several gateways, an order can now be rejected for a firm's or an account's
limit that another gateway's orders filled, and, with `reject`, for a stale copy. A gateway's own
positions, daily volumes and firm exposure now outlive its restart, for what is in the shards'
logs (an RFQ trade is not: it has no log entry until T-0310).

## Consequences

- **Exact firm-wide limits need all of a firm's sessions on one gateway,** and exact account
  limits need all of an account's trading on one gateway, as ADR 054 says.
- **Admin resets of positions and daily volumes** (Feature 018, Rules RL-ADMIN-2 and RL-ADMIN-3)
  are specified and not built: no admin command resets either store (checked while building this
  task). Built as specified, a reset would change one gateway's own store and no replica's, and be
  undone on a cluster by the next read-back; T-0589 carries them through the log when they are
  built. Feature 018 says so.
- The client block (3), the checkpoint format (4) and the read-back protocol's version (3)
  change: a replica's directory and the shards' directories start again, as at every step.

## Tests, by acceptance box

1. **Equal places, equal totals:** two replicas read the same recordings to the same places (and
   one through a restart from a checkpoint); their checkpoints and whole publications are equal
   byte for byte. Unit tests of each table's rules (a fill by side, a replace's values, an end, a
   suspended order, a cut on one shard, a move, a record-less fill).
2. **The overshoot:** two gateways on one cluster, a firm with a session on each, a firm exposure
   limit. The replica's publications are paused for a set time while both gateways send; the test
   takes its own timestamps, computes the allowed overshoot from the configured `max-age` and what
   the other gateway admitted in that window, checks the admitted total against it, and then shows
   the next order rejected on both gateways once the copies hold the excess. For an
   account's position, the test measures what the checked position missed against the other
   gateway's fills in the window (section 6).
3. **Stale copy:** a gateway whose replica stops publishing rejects an order that adds exposure
   for a firm with a session elsewhere, and one for an account with a limit; admits one for a firm
   wholly on it with no account limit, one with no limit at all, and a cancel; reports the gauges
   and the log line; with `continue` it admits. A unit test of the age: a place before the highest record of the last slot to leave the window is stale; an idle shard is fresh; an entry not yet acknowledged ages the copy from its send; an
   entry acknowledged past the place ages it from its send, **and a reader that then catches up
   does not make it fresh**; a place older than the send slots is stale, and no send is held up; silence past
   `max-age` is stale.
4. **No wait on the order path:** `MatchingClusterLatencyBenchmark` as for T-0519 (the matching hop);
   and a new benchmark of the gateway's checks (`PreTradeValidator` with the four rules on, without
   and with a copy) on the laptop, with no new allocation per order. The cost of a whole
   publication of 100,000 and 1,000,000 rows on the replica's applying thread is measured and
   stated.

## The choices

- **By producer, not a ledger of the gateway's own sends after the place.** Both are exact for the
  own sessions; the producer split needs no record numbers on the check path, at the cost of rows
  ×(gateways).
- **What the gateway counted goes in the block,** not recomputed by the replica: the replica has no
  reference data, and counting the same value is what keeps own and others' shares consistent.
- **Values, not differences, in publications,** with a heading every interval and a whole one on a
  gap: a lost message costs one interval and a whole publication, never a wrong sum.
- **Age on the gateway's clock,** from record arrival and from its own acknowledged entries.
- **`reject` by default:** the safer of the two.
- **Not built here:** busts (T-0537), admin resets through the log (T-0589), the venue-wide resting
  total (T-0587's question), a firm-wide position or volume limit (no rule asks for one).

## Rejected

- **The replica decides the breach:** T-0588 (a lease) and T-0587 (the levels).
- **A gateway reads every shard's events itself to count the others:** it would hold the others'
  sessions' orders, which is the replica's job, and would rebuild them at every restart.
- **A whole publication every few seconds:** with a heading every interval a gap is seen at once,
  and a periodic whole publication would cost the applying thread with large tables for nothing.

## As built (T-0584, 2026-12-05)

Built as the decision says, with these departures and findings:

- **The gateway subscribes to the replicas in the order of `market.session.read-back.replicas`,** not
  the read-back's own choice first (section 4). It moves to the next one after 5 seconds without an
  accepted publication, as the section says.
- **What is reported** (section 5): the gauges `session.firm-totals.age` and `session.firm-totals.stale`
  and the counter `session.firm-totals.stale-rejections` (`observability.md`). The totals thread takes
  the stale state and its log line at each tick, so both follow the age with no order.
- **A registration that the media driver refuses** (an endpoint whose host does not resolve) makes no
  subscription on the replica, and on the gateway is tried again until the switch moves to the next
  replica; neither totals thread stops.
- **Codex's branch review** led to: publication messages put back together from Aeron's fragments
  before they are read (a part of up to 32 KiB spans frames); an incomplete replica's totals not taken
  unless `market.session.read-back.allow-incomplete` is set (the body says whether the replica is
  incomplete); evidence older than the window treated as stale until a publication covers it (a send
  slot that the watermark passed counting as covered at the latest acknowledged record); a key's new
  sum published once per publication; the stale rule's replace check comparing counted values (a stop
  order's at its stop price); and a dropped copy reading as none.
- **An incomplete replica with `allow-incomplete` off** is asked for a whole publication at each
  renewal (once a second), since the gateway holds no copy and changes alone cannot make one: about
  7 ms a second on its applying thread at 1,000,000 rows, until the replica is complete or the gateway
  moves to another.
- **A publisher that falls behind** (more than 1,024 turns waiting) drops them and makes every
  subscription wait for a whole publication.
- **The evidence is refreshed by the totals thread every millisecond** (`TotalsClient`), so the age
  that a check reads is late by at most that.
- **N-2F now checks against the resolved limit** (`MAX_FIRM_OPEN_EXPOSURE`), not the limits that
  `FirmOpenOrderTracker` was made with. That map is built from the sessions registered when the bean is
  made, and on a cluster gateway, whose firm sessions are mirrored in later, it held no firm, so
  N-2F never refused (found by this task's system test; a fault on `master` too).
- **Admin resets (Rules RL-ADMIN-2 and RL-ADMIN-3) are not built,** so nothing is refused; T-0589 says
  what is left.
- **A suspended order is counted in its session's resting orders after a read-back,** as the live path
  counts it (the T-0513 installer counted it in neither), and in its firm's only when its block says
  the firm counted it.
- **A send in a millisecond slot that an earlier acknowledgement had covered** makes the slot uncovered
  again (`ShardFreshness.sent`); the first build kept the earlier, lower, record, which could make a
  copy look fresher than it was (found by this task's unit tests).
- **Saturation:** a firm row closes by subtracting what it opened with; a row that had saturated would
  not return to 0 exactly. It cannot arise: a counted value at `TOO_LARGE` exceeds every firm limit and
  is refused before it is counted.

### The tests, by acceptance box

1. **Equal places, equal totals:** `TotalsRecordsTest` (two states fed the same records, one restarted
   from a checkpoint midway: byte-identical checkpoints and whole publications; each table's rules),
   `TotalsTest`, `TotalsProtocolTest`, `CheckpointFileTest`; the publication over Aeron in
   `TotalsPublicationTest` (whole, changes, gaps, another start id).
2. **The overshoot:** `SeveralGatewaysSystemTest.aFirmOnTwoGatewaysOvershootsOnlyWhileTheTotalsAreBehind`
   (two gateways, a firm limit of three orders, both replicas stopped with SIGSTOP: each gateway admits
   its three within the bound, so the overshoot is exactly the other's three; past the bound both
   reject for the stale copy; once the replicas go on, both reject for the firm's limit). For N-3 and
   N-4, `PreTradeValidatorPublishedTotalsTest` shows that the checked position and volume are the own
   plus the copy's, and so miss only what the copy misses.
3. **Stale copy:** `PreTradeValidatorPublishedTotalsTest` (each case of section 5's rule, `continue`,
   the gauges' state), `ShardFreshnessTest` (arrival and own-entry evidence, a reader that catches up,
   slots that leave the window), `TotalsCopyTest` (silence, a stale shard), and the system test's stale
   phase.
4. **No wait on the order path:** below, "What was measured".

### What was measured

On the development laptop on 2026-12-05 (`performance-targets.md`, "Published totals and the
gateways' copies"):

- **The matching hop** (`MatchingClusterLatencyBenchmark`, as for T-0519): within 3 µs of `master` at
  p50 and p90 at 1,000 and 5,000 orders a second, the p99 ranges overlapping; 0 to 2 bytes allocated
  per command on the matching thread on both trees.
- **The gateway's checks** (`FirmTotalsCheckBenchmark`): 166 ns without a copy, 172 ns with the copy
  (10,000 firms and accounts of another gateway); 392 bytes per check on both, all of them `master`'s.
- **A whole publication:** 1 ms (100,000 rows) and 7 ms (1,000,000 rows) on the replica's applying
  thread; 6 ms and 42 ms on the publisher's thread for each subscriber.
- **Not measured:** the gateway's order-to-acknowledgement path over FIX; the gateway's applying of a
  large whole publication; the production target.

### Not tested

- **A switch of replica after 5 seconds of silence** is unit-tested only through the copy's drop and
  the client's code path; no test stops one replica and checks that the gateway subscribes to the next.
- **The session-rules test of two gateways** (`twoGatewaysServeOneFirm`) failed twice on a first run with
  three of five orders admitted ("Firm open exposure limit exceeded"). The cause was this task's own
  overshoot test: the module's test instances are per class, so its firm limit of three orders carried
  over to the next test of the class. It is reset after each test now (T-0593).

