# ADR 059 — Breach levels: what passing a firm-wide limit does, and blocks that come from the log

**Status:** Accepted and built (T-0587, the second part of step 4b of [ADR 054](054-shard-log-only-truth.md);
2026-12-05). Design review: the stand-in reviewer in seven rounds, then Codex in two passes; the user
then chose "Stand-in's approval, build". Where the build departs from the text below, "As built
(T-0587)" says so; it wins. The user split step 4b in three on 2026-12-05 ("Split into three"): the published totals are
[ADR 058](058-published-totals.md) (T-0584, built), these levels are T-0587, and the deciding replica's lease
is T-0588. The user's decisions are marked *(user)*. Everything else was decided here without asking (the
user's rule: take the safest option and report it), and is listed under "The choices".

## Context

- **ADR 054, decision 7:** what a breach of a firm-wide limit does is set for each limit as a list of
  levels. Each level has a threshold, an action (alert, throttle, reject new orders, reject and cancel
  all, halt) and a release rule (by itself when back under, or by an operator or a raised limit). The
  firm's deciding replica takes each action (decision 4, R9), under a lease that is T-0588. The settings
  can match real venues (the user, 2026-12-01). ADR 054 also rejects client data and rules "in the
  matching engine, or in its thread or process".
- **Real venues** (read 2026-12-05): Eurex's Advanced Risk Protection has three levels for each limit:
  a warning, a slowdown (a minimum delay of 250 to 5,000 ms between a member's non-delete transactions)
  and a halt (with or without deleting the member's orders), released by an operator. CME's kill switch
  blocks new orders and cancels working ones, and is released by hand. Cboe's CFE cancels a firm's open
  orders in the product and rejects new ones until the risk condition is reset.
- **What runs today** (read 2026-12-05):
  - The firm-wide limits are N-2F (a firm's open exposure) and R-2's firm layer (a firm's resting
    orders). Since ADR 058 a gateway checks its own count plus the other gateways' published shares, and
    admits an order while the total after it is at most the limit; it rejects the order that would pass
    it (`EXCEEDS_LIMIT`). Nothing else happens. A firm can still go past its limit: on several gateways by
    what was admitted while the copies were behind (R6), and anywhere when an operator lowers the limit.
  - **Kill switches** (Feature 020): the admin sends `BLOCK_TARGET` straight to a session process, which
    adds the target to its in-memory `KillSwitchRegistry`, and then `KILL_SWITCH_*` through the matching
    path, where each instrument cancels the target's orders. `UNBLOCK_TARGET` clears the registry and sends
    `KILL_SWITCH_RELEASE`. The engine keeps no block. The engine's `KILL_SWITCH_ACK` goes to the event log
    only (`InstrumentProcessor.appendToEventLogOnly`), and a cluster member has no event log: **on a
    cluster no record of a kill switch is in a shard's output.**
  - **So on a matching cluster with several gateways, a block holds only on the gateway that the admin
    reached,** and on none after that gateway restarts (Rule KS-13). Rules KS-11 and KS-12 (the
    `TradingSessionStatus` notices) are not built: `ArtioKillSwitchNotifier` has no production wiring.
  - With several gateways, gateway 1 already sends the commands for the whole venue (the end of day,
    ADR 057).

## Decision

### 1. The levels, and their settings *(user: "Off by default")*

- **Two limits have levels:** firm open exposure (N-2F) and firm resting orders (R-2's firm layer). For
  each, a list of up to 8 levels. A level is:
  - **`at`:** a threshold, as a percentage of the firm's resolved limit (Rule CFG-2), from 1 to 1,000.
    A level is set when the firm's total is **above** `at` % of the limit (strictly). A firm with no
    resolved limit for that rule has no levels for it.
  - **`action`:** one of, from the weakest to the strongest,
    - `alert`: a log line at WARN, a counter and a gauge, and a record in the shards' output (section 3);
    - `throttle`: at most one request that is not a cancel per `gap` (1 ms to 60 s) for the firm, on
      each gateway (section 5);
    - `reject-new`: new orders and replaces of the firm are refused; cancels go through;
    - `cancel-all`: as `reject-new`, and the firm's open orders are cancelled in every shard, and its
      suspended orders on every gateway (sections 3 and 5);
    - `halt`: every request of the firm is refused, cancels too, and its orders are cancelled as for
      `cancel-all`.
  - **`release`:** `auto` (allowed for `alert` and `throttle` only), with `release-below`, a percentage
    below `at`: the level ends when the total is at or below it; or `operator`: the level ends only when
    an operator releases it, or when the firm's limit is raised (section 4).
- **Off by default:** no level is set, and the venue behaves exactly as today. A list is set for each limit
  for the whole venue, and may be replaced for a firm:

  ```
  market.risk.breach-levels.firm-open-exposure[0].at=80
  market.risk.breach-levels.firm-open-exposure[0].action=alert
  market.risk.breach-levels.firm-open-exposure[0].release=auto
  market.risk.breach-levels.firm-open-exposure[0].release-below=75
  market.risk.breach-levels.firm-open-exposure[1].at=90
  market.risk.breach-levels.firm-open-exposure[1].action=throttle
  market.risk.breach-levels.firm-open-exposure[1].gap=500ms
  market.risk.breach-levels.firm-open-exposure[1].release=auto
  market.risk.breach-levels.firm-open-exposure[1].release-below=85
  market.risk.breach-levels.firm-resting-orders[...]...
  market.risk.breach-levels.firms.<firmId>.firm-open-exposure[...]...   # replaces the venue's list for that firm
  ```

  A firm's list replaces the venue's list for that limit whole (it is not merged level by level); an
  empty firm list (`firms.<firmId>.firm-open-exposure=`) turns that limit's levels off for the firm.
- **The lists are read at start only.** They are not changed at runtime (Rule CFG-3 changes limits, not
  levels). They matter only on the decider (section 2): every value a gateway acts on travels in the
  command, so gateways with other lists act alike.
- **Checked at start:** levels in ascending `at`, each `at` distinct, `release-below < at`, `gap` in range
  and set only on `throttle`, `auto` only on `alert` and `throttle`. A venue with a fault in them refuses
  to start.
- **An example profile** in the settings catalog, after Eurex: above 80 % `alert` (auto, at or below 75 %),
  above 90 % `throttle` 500 ms (auto, at or below 85 %), above 100 % `reject-new` (operator), above 110 %
  `cancel-all` (operator).
- **Today's check stays:** an order that would take the firm above 100 % of its limit is still rejected
  on its own (`EXCEEDS_LIMIT`), whatever the levels say. Admission alone reaches 100 % and no more, so a
  level at 100 % or above is set only by what passed the limit anyway: R6's overshoot, or a lowered limit.

### 2. Who decides, until T-0588

*Changed by T-0588 ([ADR 060](060-deciding-replica-lease.md)): on a matching cluster the decider is the aggregation
replica that holds the deciding lease, as producer 4094, fenced in each shard; it reads the totals and the shards'
states from the replica, and the limits and lists from its own start. Off a cluster this section stands. The
take-up below is the same, from the replica's tables.*

- **A level is entered and left by one process, the decider,** in each venue:
  - on a matching cluster, gateway 1, as for the end of day (ADR 057); a spare that takes producer 1
    over becomes the decider with it;
  - not on a cluster (Topology A, and the B and C command log), the one session process.
- **The decider evaluates each firm that has levels** on its totals thread, never on the order path: after
  each publication it accepts (ADR 058 section 4) and every 10 ms for its own changes. The firm's total
  is its own count plus the copy's other producers' shares, the sum that N-2F and R-2 read. A firm's
  **active levels** are a bit set for each limit: a level is set when the total is above its `at`, and
  cleared by its release rule. **A limit's action** is the strongest action among that limit's active
  levels; the firm's action, which gateways apply, is the stronger of its two limits' actions, combined
  by each gateway (section 5), never written into one limit's command.
- **When a limit's active levels change for a firm, the decider sends one command, `BREACH_LEVEL`,** to every shard
  (section 3). It states the whole state, not a change, so a repeat changes nothing but the cancels of
  section 3. It is sent to each shard until that shard's output reports it (R1). If the levels change
  again first, the newer command replaces the older for the shards that have not reported it. A stale
  copy (ADR 058 section 5) is used as it is: a level that the decider sets late is set once the copy
  holds the total.
- **At its start the decider takes up what each shard has reported** (R1): it reads back each shard's
  breach state for each firm and limit (section 6) and merges them, for each limit: the union of the
  active bits, the highest limit carried in `price`, the largest `gap`. That is the safe side: no level
  that reached any shard is lost, and a release that reached only some shards is undone (the operator
  releases again). It then evaluates the merged state and sends it to every shard whose reported state
  differs, including a shard that a lost decider's command never reached.
- **The bits mean the decider's list at the time.** Each command carries a digest of the list that its
  bits index (the firm's list for that limit, as resolved; in `minQuantity`). A decider that reads back a
  state whose digest is not that of its own list for the firm and limit (a spare started with other
  settings, or settings changed between starts) does not read the bits by its list: it keeps that state
  as it is, sends it again unchanged where a shard differs, and holds it until an operator releases it
  (`BREACH_RELEASE`); only then does it evaluate the firm by its own list. It logs the mismatch at WARN.
  **Bits of different digests are never merged:** if the shards report a limit's state under more than
  one digest (a decider with new settings stopped while sending), the decider keeps, for that limit, the
  reported state whose action is the strongest (the safe side), sends it unchanged to every shard that
  differs, and holds it until an operator releases it, as above.
  Gateways are not affected: what they apply (the action and the `gap`) travels in the command.
- **A decider that is down sets and releases no level** until it, or its spare, is up. Levels in force stay
  in force, since every gateway holds them.
- **T-0588 changes this section:** the decider becomes the firm's deciding replica, under a lease, with
  a producer id of its own fenced as a gateway is. That replica then needs the firms' limits and the
  levels' settings, which a replica does not have today; T-0588 says how it gets them. Sections 3 to 6
  stay as they are: they act on `BREACH_LEVEL` whoever sends it.

### 3. The command and its records; nothing is held in the matching process *(user: "Gateways + a second sweep")*

- **`BREACH_LEVEL`** is a matching command (a new `CommandType`; `MatchingCommand` gains no field):
  `firmId`; the limit in `side` (1 open exposure, 2 resting orders); the limit's bit set in `quantity`;
  **the limit's own action** in `orderType`; the digest of the list the bits index in `minQuantity`
  (section 2); the throttle's `gap` in nanoseconds in `stopPrice` (0 if none; the
  largest `gap` of that limit's active `throttle` levels); and in `price` **the highest limit under which any active `operator` level of that
  limit was set** (section 4). The engine treats it
  as a kill switch of the firm when the action is `cancel-all` or `halt` (each instrument cancels the
  firm's orders, with the text "Breach level"), and does nothing to orders otherwise. It keeps no state
  of it.
- **The records.** On a cluster the service writes one output record of a new kind, `OUT_BLOCK`, for each
  `KILL_SWITCH_*`, `KILL_SWITCH_RELEASE` and `BREACH_LEVEL` command that it applies, after the engine has
  applied it: the command's type and its values (scope and target, or firm, limit, bit set, action, gap,
  limit and digest). It has session 0, so every gateway keeps it (ADR 057 section 4). It is an echo of the
  command; the service keeps nothing from it. Not on a cluster, the engine's `KILL_SWITCH_ACK` goes on as
  today, and a `BREACH_LEVEL_ACK` beside it on the same path.
- **The matching process holds no block and refuses nothing for one,** as ADR 054 requires. Blocks are
  enforced by the gateways (section 5). An order that a gateway admitted before it read the record of a
  block can still reach a shard after the cancel, and rest there. So:
- **The second sweep: each gateway cancels its own orders that landed after a block.** A gateway reads
  each shard's output in record order, so it reads a block's record `R` in shard `S` before any later
  record of that shard. **`R` is the record from which `S` has held the target blocked without a break:**
  a later record that repeats a block (a resend, or a stronger level) does not move it; a release record
  ends it. From then, while `S`'s last record of the target says it is blocked (a kill
  switch, or a firm at `reject-new` or stronger), **each of the gateway's own orders of the target whose
  acceptance record in `S` comes after `R`** was admitted before the gateway knew of the block, and would
  have been refused in log order. The gateway sends a cancel for it at once, **as a venue cancel** (the
  way `GtdExpiryMonitor` cancels an expired order: not through step 0 or the client's request checks, so
  `halt` does not stop it), and the client gets an unsolicited cancel with the text "Kill switch" or
  "Breach level". If the order has a client request outstanding (a replace), the venue cancel is sent
  anyway; should the replace land first and the venue cancel then be refused, the gateway sends it again
  when the replace is answered, while the order is open and the target still blocked in that shard.
  **A sweep cancel that cannot be dispatched** (the gateway's dispatch queue is full) is kept and tried
  again, as `GtdExpiryMonitor` requeues its cancels, until it is sent or the order closes or the target
  is released in that shard. Only the gateway that owns an order cancels it, so there is
  one writer per order and nothing races with a release: an order accepted after `S`'s release record is
  not swept. No time bound, no acknowledgement tracking and no resend of the block are needed: the order
  of each shard's records is the barrier, whatever the ingress's back pressure.
  - **At a read-back** the same rule runs over what is read back: the answer gives each shard's block
    states each with the record that began its continuous block (section 6), and each open order's record
    its origin's record number (ADR 055); the gateway cancels each of its own open orders of a blocked
    target whose origin is after that record in that shard, before it opens its acceptor. **Its suspended
    orders of a firm under `cancel-all` or `halt`** are ended whatever their origin (the engine never saw
    them, so no cancel of the block reached them; section 5).
  - **A replace** of a target's order that lands after a `reject-new` block (which cancels nothing) is
    applied: the order stays, as it was, with the replace's values. A replace after a cancelling block
    finds the order gone and is refused by the engine as today.
- **Not on a cluster** the session process applies a block itself before it sends the command (Feature
  020's first step), there is one gateway and one path into matching, and no sweep is needed.
- *Since T-0523 (ADR 061):* a kill switch's record (`KILL_SWITCH_ACK`) carries the command's venue
  command id in `fillId` (0 for none). On a cluster `KILL_SWITCH_*` and `KILL_SWITCH_RELEASE` sent by a
  gateway are venue commands: the id is in the command's `orderId`, each shard applies it once (a repeat
  with its id is passed over and writes no record), and the gateway's next instance takes up one that
  some shard lacks. From the admin process they keep id 0 until #594. What each does in a shard, and how
  gateways enforce a block, do not change.

### 4. Releases

*Changed by T-0588 ([ADR 060](060-deciding-replica-lease.md), section 4) on a matching cluster: every gateway
queues a `BREACH_RELEASE` command for shard 0, and the deciding replica applies it; the answer says it was queued.*

- **`auto`:** the decider clears the level when the total is at or below `release-below`, and sends the
  new bit set.
- **`operator`:** an admin command, `BREACH_RELEASE(firm, limit)`, over REST
  (`POST /admin/breach-levels/firm/{firmId}/{limit}/release`) and the FIX admin session. It clears every
  `operator` level of that firm and limit; the decider then sends the new bit set. The command is served
  by the decider alone, so that one process writes the levels and no two writers race in the shards; on
  any other gateway it is refused with a text that names the decider. If the total is still above a
  level's `at` when it is released, the decider sets that level again at its next evaluation, as Eurex
  does.
- **A raised limit:** the `operator` levels of a limit are cleared when the firm's limit as it is now is
  **higher than the highest limit under which any of them was set** and the total is at or below `at` of
  the new limit, each level by its own `at`. That highest limit travels in the command (section 3), so a
  decider that takes over has it; using the highest is the safe side when the limit was lowered between
  two levels. A fall of the total with the limit unchanged (by cancels, fills, or the level's own
  `cancel-all`) is not a release.
- **Kill switches** are released as today, by `UNBLOCK_TARGET`, which sends `KILL_SWITCH_RELEASE`. Kill
  switches are not single-writer: a kill switch sent through one gateway and a release sent through
  another can be applied in opposite orders in two shards, which leaves the target blocked (any shard,
  section 5). It fails safe; the operator sees it in `QUERY_BLOCKED` and sends the release again.

### 5. What every gateway does

- **Every gateway reads `OUT_BLOCK` records** (on a cluster; `KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK`
  elsewhere) and keeps, for each target and shard, what that shard's last record of it said. **A target is
  blocked on the gateway if any shard holds it blocked**. For breach levels it keeps each shard's last
  record **for each firm and limit**, and the firm's action is the strongest over both limits and every
  shard: the safe side while a command is reaching the shards. A release of one limit therefore never
  ends an action that the other limit holds.
- **A local `BLOCK_TARGET`** (Feature 020's first step) still blocks the gateway it reaches at once. On a
  cluster, a release record of that target clears it there too: the record wins, so a release sent
  through another gateway ends it everywhere.
- **The order path reads them without a lock,** as it reads the kill switch today: Feature 020's step 0
  gains one lookup of the firm's breach state beside the three kill-switch lookups:
  - `reject-new` and `cancel-all`: a new order is rejected (`OrdRejReason` 99, Other) and a replace is
    refused with an `OrderCancelReject` (`CxlRejReason` 99), with the text "Breach level: firm {firmId}:
    new orders refused"; a cancel goes through;
  - `halt`: every request is refused, a cancel with an `OrderCancelReject` (`CxlRejReason` 99), with the
    text "Breach level: firm {firmId} halted";
  - `throttle`: a request that is not a cancel and comes less than the firm's `gap` (the largest among
    the `throttle` records the gateway holds for the firm, over both limits and every shard) after the firm's
    last admitted one on this gateway is rejected, with the text "Breach level: firm {firmId} throttled".
    The time is the gateway's monotonic clock (one read, which the age rule already makes with several
    gateways), and the firm's last time is one long written by the order-entry thread. With several
    gateways, a firm may send one request per `gap` on each of them: stated, not removed;
  - `alert`: nothing on the path.
- **Suspended orders:** an order that entered suspended never reaches the engine, so a shard's cancel
  misses it. When a gateway reads `cancel-all` or `halt` for a firm, it ends its own suspended orders of
  that firm as a client's cancel does (the `SUSPENDED_END` entry, ADR 056 section 2), with the text
  "Breach level".
- **No session notice is added.** Rules KS-11 and KS-12 stay not built, and Feature 020 says so; FIX
  4.4's `TradSesStatus` has no value for a firm's block. The refusals' texts say why.
- **Reported:** a gauge of the firms at each action, a counter of the requests refused for each action,
  and a log line at WARN at each change of a firm's effective action, on every gateway; on the decider, a
  counter of the levels set and released, by action.

### 6. Read back, and outliving a restart *(user: "Outlive, from the log")*

- **A replica keeps, for each shard, the blocks and breach states that its `OUT_BLOCK` records hold**, as
  everything else in it is made from the output, in its state and its checkpoint (format 5).
  For each blocked target it keeps both the latest record and the record that began its continuous
  block (section 3).
- **The read-back's answer carries them,** per shard, at the place it answers at (the protocol's version
  goes to 4). A gateway installs them before it opens its acceptor, then reads on from that place as for
  everything else (ADR 056 section 4). So a kill switch and a breach level hold on a gateway that starts
  or takes over, without the operator, and Rule KS-13 changes on a cluster. The decider reads each
  shard's breach states back the same way (section 2).
- **Topology A** (in memory) and **the B and C command log** keep Rule KS-13: blocks start empty at a
  restart, with the WARN.

### 7. The venue-wide resting total *(user: "Per gateway, stated")*

On a cluster with several gateways, R-2's venue layer (`market.pre-trade.max-venue-resting-orders`)
counts the gateway's own sessions only, as today, and Feature 018 says so: the venue can hold up to
gateways × that number. Each shard's engine refuses an order when its order pool is full, and that is the
bound for each shard (its pool is the shard's, so a total across shards would not protect it). The venue
layer has no breach levels, and nothing is added to the block, the replica or the publications for it.

## Settings

| Setting | Default | What |
|---|---|---|
| `market.risk.breach-levels.firm-open-exposure` | none | The venue's levels for N-2F: a list of `at`, `action`, `gap` (throttle), `release`, `release-below` (auto) |
| `market.risk.breach-levels.firm-resting-orders` | none | The same, for R-2's firm layer |
| `market.risk.breach-levels.firms.<firmId>.<limit>` | the venue's list | A firm's own list for a limit, replacing the venue's (empty turns them off) |

## What a client sees

Nothing changes unless levels are set, except on a cluster: a kill switch now holds on every gateway and
after a gateway restart, and a blocked target's order that was in flight is cancelled by its gateway as soon as it is accepted. With
levels: a firm above a level's threshold gets the level's action on every gateway: new orders refused
(with the texts above), its orders cancelled with the text "Breach level", every request refused, or
requests spaced by `gap`.

## Consequences

- **The decider is gateway 1 until T-0588,** a departure from ADR 054's decision 3 for this step, stated
  here.
- **A level at or above 100 % acts on the overshoot and on lowered limits only.** Thresholds below 100 %
  act before today's check does.
- **Throttle is per gateway.**
- **A block is exact in log order once each gateway has read it:** an order of a blocked target that
  lands after the block is accepted by the engine, and then cancelled by its own gateway as soon as the
  gateway reads its acceptance (section 3). Between the two it is on the book and can trade. Rule KS-4's
  promise holds in that form; Feature 020 says so.
- **The replica's checkpoint (5), the read-back protocol (4) and the output's record kinds change.** The
  cluster directories and the replicas' checkpoints start again, as at every step. The service's
  snapshot does not change: it keeps nothing new.
- **Rule KS-13 holds only for Topology A and the B and C command log.**

## As built (T-0587)

Where the build departs from the decision above, or settles what it left open:

- **No new record kind.** The shard records are ordinary output events of the acknowledgement types,
  `KILL_SWITCH_ACK` (a kill switch or its release) and a new `BREACH_LEVEL_ACK`, with session 0, not an
  `OUT_BLOCK` record. The clustered service writes one for each `KILL_SWITCH_*`, `KILL_SWITCH_RELEASE`
  and `BREACH_LEVEL` command after the engine has applied it; off a cluster the engine writes the same
  events to the event log, as before. Read "`OUT_BLOCK`" in sections 3, 5 and 6 as these events. Their
  fields (the target or firm, the scope or limit, block or release, the action, the bits, the gap, the
  operator limit, the digest and the command's number) are laid out in the tech design (`market-api`'s
  event types, `market-matching`'s acknowledgement).
- **The cancels carry no text from the engine.** The engine's cancels of a kill switch or a breach level
  have no text. The gateway puts "Kill switch" or "Breach level" on the cancels of its sweep, on the
  reports it builds live; such a report sent again from a replica's report tail (ADR 056) does not carry
  it.
- **Ending a suspended order produces no client reply yet,** as a client's cancel of a suspended order
  today (T-0496): the end entry goes to the log, and the client is not told.
- **A mass cancel is not refused under `halt`.** Only single cancels go through step 0.
- **The read-back's orders carry their origin's record number,** for the sweep at a read-back. The
  replica's checkpoint is format 5 and the read-back protocol version 4; the totals' protocol shares
  that version.
- **A firm with no resolved limit** for a rule has all levels of that rule cleared (not only "no
  levels"): a level set under a limit that is then removed ends.
- **The decider runs on gateway 1 even with no levels set,** to take up, and to release, states the
  shards still hold from an earlier start. Off a cluster with no level set there is no decider, and
  `BREACH_RELEASE` answers that there is nothing to release.
- **Resend until reported (section 2's R1):** the decider keeps a pending table for each firm and limit.
  A shard has reported a state when a record of that shard states it and was read after the send; one
  that has not after 1 s is sent it again. The decider runs on a thread of its own every 10 ms on a
  one-gateway cluster and off a cluster, and on the totals thread's tick with several gateways.
- **`BREACH_RELEASE`:** admin command wire value 72; REST `POST
  /admin/breach-levels/firm/{firmId}/{limit}/release`, with `{limit}` `firm-open-exposure` or
  `firm-resting-orders`; FIX admin `UserRequest` with `UserRequestType` 14 and `Username` =
  `firmId:limit`. On any gateway but the decider it is refused, HTTP 409 over REST.
- **Metrics:** the gauge `session.breach-levels.firms{action}` and the counter
  `session.breach-levels.refused{action}` on every gateway; the counter
  `session.breach-levels.decided{action,change}` (`change` is `set` or `released`) on the decider.
- **RFQ:** a firm at `reject-new` or stronger is refused as an RFQ party (QuoteRequest, Quote,
  acceptance), as a killed one is; `throttle` does not apply to RFQ messages.

- **The example profile is in Feature 018** (Rule BL-1), not in the settings catalog, which is generated
  from the settings' own descriptions.
- **Outside a cluster the gateway does not take breach states from the records:** the decider applies a
  state to the gateway itself before it sends it and is its only writer there, so a record read late from
  the journal never overwrites a newer state (found by the branch review). Kill-switch records are passed
  over there too (Codex review): the session layer's registry owns a kill switch off a cluster and blocks
  and unblocks before the command is sent, so a block's record taken into the blocks kept refusing orders
  after a successful unblock until the release's record was read. Both stay in the journal.
- **No operator path on an orchestrated cluster yet (#594).** The system test found that an orchestrated
  matching cluster has no working admin path to its gateways (also so on `master`): admin is off in the
  gateways, the admin process lacks the parts its admin needs, and a runtime limit change on a gateway
  fails. So `BREACH_RELEASE`, kill switches and runtime limit changes cannot be issued there until #594
  (one admin for the whole venue; the user's decisions are recorded there). Until then an `operator`
  level on such a cluster is released by raising the firm's limit in the configuration and restarting
  gateway 1, which then clears it by the raised-limit rule (section 4). Breach levels work in Topology A
  and B/C, where admin works.
- **A suspended order admitted while `cancel-all` or `halt` is read is still ended** (review): the
  gateway's scan of suspended orders takes only those whose entry is dispatched, and the order-entry
  thread checks the firm's action once it has dispatched an order's entry, ending it there if the firm
  cancels; one of the two always sees the other, the end always follows the entry, and it is sent once.
- **A firm's refusing start in a shard is the firm's, over both limits** (review): it begins when neither
  limit refused and one does, and holds while either does, so a limit's release while the other still
  refuses does not move it. Each refusing row (gateway, replica, checkpoint and read-back) carries that
  start; the layouts are unchanged.
- **The sweep's cancel marker is set only for a cancel that was sent** (review): a cancel that cannot be
  queued puts the order's marker back as it was, and a refused cancel that the sweep abandons at a release
  clears the marker it set, so CINB does not take the order for one with a cancel in flight.
- **A suspended order the sweep ends is closed on the gateway** (Codex review): once its end entry is taken
  the gateway marks the order cancelled, keeps its context for the retention and releases its counts (the
  session's and the firm's open exposure and the resting-order counts), once; off a cluster, where no end
  record is written, this is the order's only close. A client's cancel of a suspended order still leaves
  the order open with its counts held until T-0496 builds its report and close.
- **A request refused as not processed does not move a throttled firm's last time** (Codex review): when
  the command (or suspended order's entry) that the checks admitted cannot be dispatched, the firm's last
  admitted time is put back as it was, so the client's retry is not throttled.
- **Off a cluster the decider ends a cancelling firm's suspended orders itself** (Codex review): there the
  engine's `BREACH_LEVEL_ACK` goes only to the event log, which the gateway may never read (Topology A with
  no persistence), so when the state the decider applies locally leaves the firm at `cancel-all` or `halt`
  it has the gateway's sweep end the firm's suspended orders at once; the poller's path stays, for a
  journal reader, and the sweep ends each order once.
- **A suspended order's end is claimed before it is sent** (Codex review): the client's cancel and the
  sweep each take the order's end claim by compare-and-set, and only the taker sends an end, giving the
  claim back if the end is not taken. A client's cancel that finds the sweep's claim sends nothing, its
  `ClOrdID` is not recorded as used, and it is refused as too late ("Order already terminal"), as a cancel
  after the sweep has closed the order is; a sweep that finds the client's claim looks again after a pause.

### The tests, by acceptance box

1. **Each action and release rule:** `BreachEvaluationTest`, `BreachDeciderTest`, `BreachLevelListTest`,
   `BreachStateTest` (market-session) and `BreachLevelSettingsTest`, `BreachDecisionTest` (market-app) for
   the decider, the settings and the start; `PreTradeValidatorBreachLevelTest`, `LogBlocksTest`,
   `KillSwitchRegistryLogTest`, `BlockSweepTest`, `ArtioOutboundEventPollerSweepTest` for the gateway;
   `VenueEventEmissionTest` (engine) and `MatchingClusteredServiceTest` (the shard's records);
   `BlockStatesRecordsTest`, `CheckpointFileTest`, `ReadBackAnswersTest` (replica) and
   `GatewayStateInstallerTest` (read-back install and sweep); `AdminCommandHandlerTest` and the
   market-admin REST and FIX admin tests for `BREACH_RELEASE`. End to end in Topology A,
   `BreachLevelsSystemTest`: throttle inside and after the gap and its automatic release, reject-new,
   cancel-all with the firm's orders cancelled, the level held after the total falls, the operator release
   over REST, and the release by a raised limit (kill switches there: `AdminKillSwitchRestTargetSystemTest`).
2. **Several gateways:** `SeveralGatewaysSystemTest.aFirmPastItsBreachLevelsIsCancelledAndRefusedOnBothGateways`:
   a firm resting-orders limit of 3 and levels above 100 % (`reject-new`) and 160 % (`cancel-all`);
   both replicas paused, each gateway admits 3 (200 %); when they resume, gateway 1 sets both levels, all
   six orders are cancelled, and both gateways refuse new orders with the level's text; gateway 2 restarted
   still refuses. Driven by R6's overshoot rather than a lowered limit, and with no operator release or
   kill switch, because of #594 (above).
3. **No wait on the order path:** below.
4. **The documents:** Features 018, 020 and 021, `api-contracts.md`, `domain-model.md`, `architecture.md`,
   the module documents, the settings catalog and `RELEASES.md`.

### What was measured

On the development laptop on 2026-12-05 (`performance-targets.md`, "Breach levels — T-0587
measurements"), against `master` at `b97b4151`:

- **The matching hop** (`MatchingClusterLatencyBenchmark`, as for T-0519): p50 and p90 within 3 µs of
  `master` at 1,000 and 5,000 orders a second, the p99 ranges overlapping; 0 to 2 bytes per command on the
  matching thread on both trees.
- **The gateway's checks** (`FirmTotalsCheckBenchmark`): no breach level 170 ns (`master` 170 ns); with
  10,000 other firms' breach states held, the same; the benchmarked firm itself at `throttle`, about 5 ns
  more (the clock read and the last-time write). 392 bytes per check everywhere, all of them `master`'s.
- **Not measured:** the gateway's order-to-acknowledgement path over FIX; the decider's evaluation cost
  with many firms; the production target.

## Tests, by acceptance box

1. **Each action and release rule:** unit tests of the decider's evaluation (each action set above its
   `at` and not at it; `auto` cleared at `release-below` and not between it and `at`; `operator` held
   after the total falls and after its own `cancel-all`, cleared by `BREACH_RELEASE` and by a raised limit,
   set again if still above; a firm's list replacing the venue's; each limit's command carrying its own
   action, and a release of one limit leaving the other's action in force; the start's merge of the
   shards' states (union of bits, highest limit); a read-back state whose digest differs held until an
   operator release; the start check's refusals; a start that
   sends to the shard whose reported state differs); the gateway's step 0 for each action (cancel allowed
   or not, throttle's gap the largest over the firm's records of both limits, replace refused with an `OrderCancelReject`); the record of
   any shard winning, and a release record clearing a local `BLOCK_TARGET`; the engine's `BREACH_LEVEL`
   (cancels for `cancel-all` and `halt` only); the service's `OUT_BLOCK`; the gateway's sweep (its own orders of a blocked target accepted after the block's record in that shard
   are cancelled, an order accepted after the shard's release is not, another gateway's order is left to
   it, the same rule over a read-back (against the block's first record, not a repeat's), a sweep under
   `halt`, a sweep with a replace outstanding, a sweep cancel retried when the dispatch queue is full, a
   suspended order ended at a read-back under `cancel-all`); a decider's start with shards of two digests; the highest limit of the active `operator` levels kept
   when the limit was lowered between two of them; a suspended order ended on `cancel-all`; the replica's blocks and
   breach states (equal places, equal checkpoints) and the read-back's.
2. **Several gateways:** a system test on a cluster with two gateways and a firm with a session on each,
   levels set on firm resting orders and the firm's limit lowered at runtime to take it past each level
   in turn: both gateways throttle, then refuse new orders, then the firm's orders are cancelled on both;
   an operator release on gateway 1 ends it on both. Gateway 2 restarts while a level holds and still
   refuses. A kill switch issued through gateway 1 holds on gateway 2, survives gateway 2's restart, and
   is released through gateway 2.
3. **No wait on the order path:** `MatchingClusterLatencyBenchmark` as for T-0519, and
   `FirmTotalsCheckBenchmark` with step 0's new lookup, on the laptop; no new allocation per order.
4. **The documents:** Feature 018's requirements and design, Feature 020 (KS-4, KS-11 to KS-14 and the
   cluster's blocks), `api-contracts.md` (the refusals' values and texts), the settings catalog and
   `RELEASES.md`.

## The choices

- *(user)* Off by default; a list per limit, venue-wide with per-firm lists.
- *(user)* The venue-wide resting total stays per gateway.
- *(user)* Blocks outlive a restart, from the log.
- *(user)* Blocks enforced by the gateways, with a second sweep; nothing held in the matching process.
  **The sweep is each gateway's, of its own orders accepted after the block** (Codex's design review
  showed that a resend of the block after a delay could neither promise to catch an order held in a
  gateway's ingress nor avoid undoing a release sent through another gateway).
- **Gateway 1 decides until T-0588,** not a replica picked by a setting: gateway 1 has the limits and the
  settings, is already a fenced producer, and already sends the venue's commands. A replica would need
  reference data, an ingress client and a producer id, all of which T-0588 builds with the lease.
- **The command states the whole bit set and every value a gateway acts on,** so a repeat changes nothing
  and gateways need not share the lists.
- **A level is set strictly above `at`,** so that admission up to the limit sets no level at 100 %.
- **The raised-limit release compares with the limit the level was set under,** carried in the command.
- **One writer of levels** (operator releases go to the decider).
- **A gateway takes the strongest over the shards,** the safe side while a command reaches them.
- **Halt cancels the firm's orders** (Eurex's hard halt), so that a halted firm, which cannot cancel, does
  not keep orders that fill.
- **No new session notice:** FIX 4.4 has no `TradSesStatus` for it, and KS-11 and KS-12 were never built.

## Rejected

- **The shard refuses a blocked target's orders** (the first draft): exact in log order, but a client rule
  on the matching thread, which ADR 054 rejects (the user chose the sweep).
- **Blocks on the gateways only, with no sweep:** an in-flight order would rest until someone cancels it.
- **The sender resends the cancelling command after a delay:** no delay covers an order held in an
  ingress queue, and a resend can undo a release sent through another gateway.
- **Every gateway decides from its own view:** gateways see different totals in passing, so levels would
  flap between them.
- **The replica decides now, picked by a setting:** see above; it is T-0588's.
- **A breach level as a change (enter level n):** a lost or repeated command would leave the shards apart.
