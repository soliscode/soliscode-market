# ADR 060 — The deciding replica: breach levels decided by one aggregation replica under a lease, fenced in each shard

**Status:** Accepted and built (T-0588, the last part of step 4b of [ADR 054](054-shard-log-only-truth.md);
2026-12-06). It changes [ADR 059](059-breach-levels.md) section 2 ("Who decides, until T-0588") and
section 4's operator release on a matching cluster, as ADR 059 said it would. Design review: the
stand-in reviewer in five rounds, then Codex in two passes; after the second the user chose "Fix 1, file 2
and 3" (2026-12-06; section 4 and "Not covered"). The user's decisions are marked *(user)*. Everything
else was decided without asking (the user's rule: take the safest option and report it), and is listed
under "The choices".

## Context

- **ADR 054, decision 3 and the review's R9:** replicas read the shards at different speeds, so two
  replicas pass through different totals on the way, and one could see a breach that another never sees.
  So **one replica decides for each firm, by a lease; its action is a command with an id whose repeat
  changes nothing; and the deciding role is a producer, fenced as a gateway is: a new holder opens a new
  epoch in each shard, and the shards then refuse the old holder's actions.**
- **What runs today (ADR 059, built by T-0587):** on a matching cluster gateway 1 decides
  (`BreachDecider` in `market-session`, wired by `BreachLevelConfiguration`). It sends `BREACH_LEVEL`
  with the whole state of a firm's limit, so a repeat changes nothing; it resends to each shard until the
  shard's output reports it (R1); at its start it takes up what every shard reports. Its totals are its
  own count plus the other gateways' published shares. `BREACH_RELEASE` is served by gateway 1 alone,
  so while gateway 1 is down no level is set or released, and an operator cannot release one through
  another gateway (noted on #588 by T-0587's design review).
- **The fence exists for every producer** (ADR 056 section 1, built): `OPEN_EPOCH` makes the shard give
  the producer a new epoch and write a fence record (`OUT_FENCE`); a request of an older epoch is refused
  (`STALE_EPOCH`); a client that reads a later fence record of its producer, or is refused, is fenced and
  sends nothing more (`ClusterCommandClient`).
- **A replica** (ADR 055) is a process of its own (`aggregation-replica` in `market-app`) that reads
  every shard's output and log from a follower on one applying thread. Since ADR 058 it keeps each
  firm's open exposure and resting orders by producer (`Totals`), and since ADR 059 each shard's block
  and breach states (`BlockStates`). It sends nothing to a shard, has no producer id, and has no
  reference data: no firm's limit, no level lists.
- **The orchestrator's etcd** already holds leases (the coordinator's) and the gateways' bindings, and
  every orchestrated deployment has it. Replicas are deployed two or more to a venue.

## Decision

### 1. One deciding replica for the venue, by a lease

- **One replica decides for every firm.** R9 asks for one decider for each firm; one for all firms meets
  it, and a lease for each firm would add keys, campaigns and producers for no gain at this venue's size
  (the evaluation is a few lookups for each firm every 10 ms, off the order path).
- **The lease is an etcd key,** `<prefix><region>/breach-decider` (prefix
  `market.aggregation.decider.key-prefix`, by default the orchestrator's `/market/orchestrator/`),
  written with an etcd lease of `market.aggregation.decider.lease-ttl` (default 5 s) that the holder
  keeps alive. Its value names the holder (the replica's host id, and when).
- **A replica campaigns only while it is ready** (ADR 055: it has read every shard up to a recent place).
  It creates the key if none exists (a compare on create revision 0) under its lease; otherwise it
  watches the key and tries again when it is deleted or its lease ends.
- **The lease's token is the key's etcd create revision,** which etcd raises at every creation of the
  key: a later holder always has a higher token than every earlier one.
- **A holder that loses its lease stops deciding at once:** when a keep-alive is refused or the lease
  has not been renewed for its TTL, it closes its connections to the shards (its pending sends are
  dropped) and campaigns again. **Safety does not lean on that timing:** the fence and the token
  (section 2) are what stop an old holder's actions, however late it learns it has lost the lease.
- **A holder that is fenced revokes its lease** before it campaigns again, so that the key does not stay
  held by a process that no longer decides.
- **etcd configured but out of reach** is waited for, and never taken as "no holder".
- **Without etcd** (a cluster started by hand, as some system tests are), a replica decides only if it
  is told to (`market.aggregation.decider.mode=always`); then it decides from its start, with no lease
  and token 0. **A fenced `always` replica stops deciding until it is restarted,** and logs it at ERROR:
  it never opens again by itself, so two such replicas cannot fence each other for ever (both may end
  fenced; then nobody decides until one is restarted). The settings catalog says to set it on one
  replica only.
- **`market.aggregation.decider.mode`:** `off` (the default: this replica never decides), `lease`
  (campaign for the lease; requires the etcd settings) or `always`. The orchestrator sets `lease` on
  every replica of a deployment with a matching cluster and etcd, with the etcd endpoints, prefix,
  region and the replica's host id. **A manifest with a matching cluster and replicas but no etcd** gets
  `always` on its first replica (in the manifest's order) and `off` on the others.
- **A replica in `off` with breach levels configured** (`market.risk.breach-levels.*` set) logs a WARN at
  its start that it does not decide, so a deployment where nobody decides is seen.

### 2. The deciding role is a producer, fenced in each shard

- **The decider is producer 4094,** one id for the role, shared by every replica as a gateway's id is
  shared with its spare. Gateways are now 1 to **4093**; the admin process stays 4095. Every place that
  checks a gateway's number or a session process's producer id refuses 4094: the manifest validator and
  a host's `gateway` (`ManifestValidator`, `HostSpec`), the venue's start-up check (`GatewayCountCheck`),
  `SessionIds` and the matching channel's settings for a session process (`MatchingChannelCluster`).
- **A new holder fences the old one before it decides:** it connects a `ClusterCommandClient` with
  producer id 4094 to each shard's ingress and opens an epoch in each (`OPEN_EPOCH`). Each shard gives it
  an epoch above the old holder's and writes the fence record; from that entry on, every `BREACH_LEVEL`
  of the old holder is refused (`STALE_EPOCH`), and the old holder, reading the refusal or the later fence
  record of producer 4094 in that shard's output, is fenced.
- **The open carries the lease's token, and a shard refuses an open with a lower token than it has
  granted.** A client asks again every half second while an open is unanswered, and each copy is a new
  grant; so without the token an old holder's late copy (sent before it stalled past its lease) could land
  after the new holder's and take the shard back. With it, each shard keeps, for each producer, the
  highest token it has granted under (with the marks, in its snapshot: version 8), and answers an open
  whose token is lower with a refusal, in log order on every member alike, writing nothing and taking no
  command number; the client that gets it is fenced. Equal tokens are granted, as today (the same
  holder's copies, and `always` mode's 0). Gateways and the other producers send token 0 and are
  unchanged.
- **The decider's clients do not open again by themselves at a restored log** (`stopAtRestore`): a
  restore fences the decider as a fenced one, and it takes up again through a new campaign (or, in
  `always` mode, a restart).
- **A fenced decider stops deciding and campaigns again; its process goes on** (the replica still
  serves gateways). This differs from a gateway, whose process exits with status 71: the replica's other
  work does not depend on the epoch.
- **The holder takes up the shards' state after its fence,** as ADR 059 section 2's start does, but from
  the replica's own `BlockStates`, and only once the replica's place in every shard is at or past its own
  fence record. Every action of the old holder that any shard applied is before the
  fence record, so the new holder's take-up sees it; none after it is applied.
- **The action is a numbered request,** `(producer 4094, epoch, request number)`, which is its id in each
  shard: a client's resend of it after a change of leader is discarded as a duplicate (ADR 041,
  `ProducerMarks`). And since it states the whole state of the firm's limit, a second holder's or a later
  repeat of the same state changes nothing but the cancels of a cancelling action, which find no order
  (ADR 059 section 3).

### 3. What the decider reads in a replica

- **The totals:** a firm's total is the sum, over every producer, of the replica's `Totals` row for the
  firm: exact at the replica's place, in each shard's log order, where gateway 1 read its own count plus
  copies of the others'.
- **The shards' states:** `BlockStates` (ADR 059 section 6), for the take-up and for "reported" (R1): a
  shard has reported a state when a breach record of that shard states it and was applied after the send.
- **The limits and the lists:** the replica's process loads the venue's reference data and settings as a
  gateway does, at its start: the firms and their resolved `max-firm-open-exposure` (Rule CFG-2), the
  firm resting-order limit (`market.pre-trade.max-firm-resting-orders`) and the level lists
  (`market.risk.breach-levels.*`, ADR 059 section 1). **A runtime limit change (Rule CFG-3) made on a
  gateway does not reach the decider** until #594 (one admin for the whole venue) carries it. On an
  orchestrated cluster there is no runtime limit change yet anyway (ADR 059 as built). **On a cluster
  started by hand, where admin reaches gateway 1, this departs from Feature 018's Rule CFG-3 for breach
  decisions:** today `RELOAD_RISK_CONFIG` on gateway 1 reaches its decider; after this change a gateway
  enforces the new limit while the decider keeps the one it started with, so a raised limit does not
  release an operator level and a lowered one sets no level, until the deciding replica restarts *(user,
  2026-12-06: "Fix 1, file 2 and 3")*. Feature 018 says so; #594 is noted.
- **The firms evaluated:** those of the reference data, those with a list of their own, those with a
  state the decider holds, and those with a totals row.
- **Evaluation runs on the replica's applying thread,** after each step (as the totals' publication
  does), every 10 ms or when a step applied records. The replica's tables are not thread-safe, and this
  keeps them so. **The shards' clients run on a thread of their own,** `breach-decider`: connecting,
  opening epochs, sending, polling and the fence. The applying thread hands it each whole state to send
  through a bounded queue, and reads back what it publishes (each shard's grant and fence record number,
  and whether it is fenced); it never waits for it. So a shard's leader change, which a client's poll
  waits through, never stops the replica from applying records, answering gateways or publishing totals.
  A full queue is a send not yet taken, which the decider's resend rule (R1) retries. **An error on that
  thread** (a connect that times out after a shard has had no leader for its limit, an unexpected
  exception) is taken as a fence: the clients are closed, the holder revokes its lease and campaigns
  again (an `always` replica stops deciding, as when fenced), and the thread is started anew for the next
  take-up. So the lease is never kept by a replica that has stopped deciding.
- **A shard that answers `WRONG_VERSION`** (it runs another release of the cluster protocol) is a fault of
  the deployment, not of the moment: the holder closes its clients, revokes its lease, logs at ERROR and
  **stops campaigning until its process is restarted** (gauge `aggregation.decider.wrong-version`), so
  that it neither keeps the lease nor takes it back at once. Another replica, if of the right release,
  then takes the lease.
- It adds nothing to the order path: a gateway's checks and a shard's engine are unchanged.
- **The code:** the decider stays in `market-session` (`BreachDecider`, which then reads the shards'
  reports through an interface that `LogBlocks` and a replica's adapter over `BlockStates` both
  implement); `market-app`'s replica role wires it to the replica through a hook on the applying thread.
  `market-aggregation` gains no dependency on `market-session`.

### 4. The operator's release on a cluster goes through the log

- **`BREACH_RELEASE(firm, limit)` is accepted by every gateway on a cluster,** over REST and the FIX
  admin session as today. The gateway sends a new matching command, `BREACH_RELEASE` (firm in `firmId`,
  the limit in `side`), to shard 0. The engine does nothing with it; the clustered service echoes it as
  an output record, `BREACH_RELEASE_ACK` with session 0, as it echoes `BREACH_LEVEL`, and keeps nothing.
  The gateway answers that the release was sent to the deciding replica, not what it changed: the
  outcome (levels released, or set again because the total is still above them) is in the decider's log
  and counters, and in the `BREACH_LEVEL` records that follow.
- **Every release the decider applies is answered with a state in shard 0:** after it applies a release
  it sends shard 0 a `BREACH_LEVEL` for that firm and limit, **whether or not the state changed** (the
  "none" state when no level is held; the same state when the released levels are set again at once, or
  when there was nothing to release). A repeated state changes nothing (ADR 059 section 3), but for a
  cancelling state's cancels, which can cancel only an order that landed after the block and that its
  gateway has not swept yet: the block's own effect. Only on a cluster (off one the session process
  applies the state itself), and the answer is sent to shard 0 even when shard 0 already reports that
  state: the resend-until-reported rule (R1) must not pass it by.
- **Every state names the last release it reflects:** each `BREACH_LEVEL` the decider sends carries the
  shard-0 record number of the last release it has applied for that firm and limit (0 if none), in the
  command's `orderId`, which a breach level does not otherwise use, and its `BREACH_LEVEL_ACK` echoes it.
  So a later state of the same holder, which reflects the release, clears it too (a state that replaced
  the answer before it was sent), while an old holder's state sent before it read the release names an
  earlier one and does not.
- **The replica keeps, for each firm and limit, shard 0's pending release:** the number of a
  `BREACH_RELEASE_ACK` record, set by that record and cleared only by a `BREACH_LEVEL_ACK` of the same
  firm and limit in shard 0 that names that release or a later one (in `BlockStates`, apart from the
  breach rows, which a "none" state removes; and so in its checkpoint: format 6). An ordinary state
  change that lands after the release does not clear it. So a release is pending from its record until
  the decider's answer to it.
- **The deciding replica applies each release** exactly as `BreachDecider.release` does today, and sends
  the new state: live, each release record it reads after its take-up, once (it keeps the last release
  record it applied for each firm and limit); and **at its take-up, every pending release.** So a release
  that shard 0 logged while no replica decided, or while the new holder waited for another shard's fence,
  is applied when a holder takes up. A release can be applied twice only if a holder applied it and lost
  the lease before shard 0 logged its answer; the second application is then within that short window,
  on nearly the same totals. A client's resend of the
  command is discarded by the shard (`ProducerMarks`), so each request is one record and one release.
- **So a release works through any gateway whose admin works, and while any replica can decide,** which
  settles the first note on #588 where admin reaches a gateway (a cluster started by hand). **On an
  orchestrated cluster no admin path reaches a gateway yet** (ADR 059 as built, #594), so there an
  operator level is released by raising the firm's limit in the configuration overlay and restarting
  every replica, the holder last (the lease can move to any of them, and each must start with the raised
  limit); ADR 059's workaround, restarting gateway 1, no longer applies. #594's admin can send the same
  command.
- **A release half applied when the lease moves** (Codex's design review; *user: file it*): the holder
  answers in shard 0, which clears the pending release, and stops before another shard has taken the
  new state; the new holder's take-up merges that shard's old state back (ADR 059 section 2's union), and
  the release is undone with nothing pending. The operator sees the level still in force and releases
  again (filed, see "Not covered").
- **The answer on a cluster** says what the gateway knows, that it queued the command for shard 0, not
  that the shard took it (the gateway's client keeps it and sends it, after a change of leader too): over
  REST, HTTP 202 with the text "queued for shard 0; the deciding replica applies it", or HTTP 503 with
  "not queued: the gateway could not take it; try again" when the gateway's dispatch refuses it (its
  client to shard 0 fenced or closed; a full outbox is waited on); over the FIX admin session, `UserStatus` 1 (accepted) or 7
  (refused, the admin session's value for every failure) with the same texts. Whether the release was
  applied shows in the next `BREACH_LEVEL` records, the decider's log and its counters. `api-contracts.md` and the admin and session module documents say
  so; off a cluster the answers stay as they are.
- **Off a cluster** (Topologies A, B and C) nothing changes: the one session process decides, and serves
  `BREACH_RELEASE` itself, with its answer.
- **Kill switches** are unchanged (ADR 059 section 4).

### 5. What gateways do

- **No gateway decides on a cluster.** Gateway 1's decider goes; every gateway applies what the shards
  report, as gateways 2 and up do today (ADR 059 section 5). `BreachLevelConfiguration` keeps the
  decider off a cluster only.
- A gateway's level lists are read only for the start-up check; on a cluster they are the decider's
  concern, and every value a gateway acts on travels in the command (ADR 059 section 2).

## Settings

| Setting | Default | What |
|---|---|---|
| `market.aggregation.decider.mode` | `off` | `off`, `lease` (campaign for the etcd lease) or `always` (decide with no lease: a cluster without etcd, one replica only) |
| `market.aggregation.decider.etcd-endpoints` | none | The orchestrator's etcd; required with `lease` |
| `market.aggregation.decider.key-prefix` | `/market/orchestrator/` | The lease key's prefix |
| `market.aggregation.decider.region` | none | The venue's region; required with `lease` |
| `market.aggregation.decider.holder-id` | the host name | This replica's name in the lease's value |
| `market.aggregation.decider.lease-ttl` | `5s` | The etcd lease's time to live |

**Metrics, on a replica:** `aggregation.decider.holder` (1 while this replica holds the lease and
decides), `aggregation.decider.fenced` (a counter), `aggregation.decider.take-ups` (a counter), and the
decider's counter, renamed `aggregation.decider.decided{action,change}` (it was
`session.breach-levels.decided` on gateway 1; it stays so off a cluster).

The replica role also reads the reference data's firms and limits and `market.risk.breach-levels.*`.

## What a client sees

Nothing changes in what a breach level does. On a cluster a level is set and released while any replica
holds the lease (no longer while gateway 1 is up), and an operator's `BREACH_RELEASE` is accepted on any
gateway that admin reaches (not yet on an orchestrated cluster, #594), and answered "sent", or refused
when shard 0 does not take it.

## Consequences

- **ADR 054's decision 3 holds as written:** the one decision outside a gateway and the engine is the
  deciding replica's. ADR 059's departure ("gateway 1 until T-0588") ends.
- **A replica now sends to the shards** (one producer, 4094) and needs reference data and the level
  lists. A replica that does not decide sends nothing, as before.
- **The decider's totals are the log's,** so a level is set when the shards' logs pass its threshold, not
  when gateway 1's view does.
- **The gateways' range shrinks to 1 to 4093.**
- **A runtime limit change does not reach the decider until #594.**
- **The matching service's snapshot goes to version 8** (each producer's highest open token), and **the
  replica's checkpoint to format 6** (shard 0's pending release for each firm and limit): new cluster
  directories and no replica checkpoints at the upgrade, as at every step. The read-back's version does
  not move. One command type
  and one event type are added (`BREACH_RELEASE`, `BREACH_RELEASE_ACK`), and the open's body gains the
  token, so **the cluster protocol's format version goes to 5** (`ClusterProtocol.FORMAT_VERSION`): a
  client of an earlier release is answered `WRONG_VERSION`, not left asking.

## Not covered (to file)

- **A release half applied when the lease moves** (section 4): answered in shard 0 but not yet taken by
  another shard, it is undone by the new holder's take-up. Keeping each release until every shard has
  reported its result would close it *(user, 2026-12-06: file it)*.
- **A runtime limit change on a cluster started by hand** does not reach the deciding replica until it
  restarts (section 3), where today it reaches gateway 1's decider *(user, 2026-12-06: file it; #594)*.
- A decider whose replica falls behind (a slow follower, or a shard reader waiting for one) decides on
  that shard's out-of-date share: it can release an `auto` level early or set one late, and the lease does
  not move for it. The same holds on `master` for gateway 1's stale copy (ADR 059 section 2).
- **A reconnect that outlasts the lease** (Codex's branch review; *user, 2026-12-06: file it*, #597): the decider's
  client can send its outbox again after a reconnect that blocked past the lease's time to live. Safe by the token
  and the fence (a send after the new holder's fence record is refused, one before it is seen by its take-up).
- **etcd restored from a backup** can give the key a create revision below the tokens the shards already
  hold: every holder's open is then refused, and nobody decides until the cluster directories are made
  new. The settings catalog and the runbook say so.

## As built (T-0588)

Where the build departs from the decision above, or settles what it left open:

- **No watch of the key.** The decider's thread tries to create the key every half second while it does not
  hold it and the replica is ready (a transaction on create revision 0 under a newly granted lease, revoked
  if the key exists). The holder renews with `keepAliveOnce` every third of `lease-ttl`; the token is the
  creating transaction's revision.
- **A replica that stops deciding gives the lease up** (the branch review): the replica's applying thread stamps
  each step on the decider's thread; a holding whose steps stall for 10 s (the replica stopped reading after a
  reader's error; well above the holds of a replica that still reads, an archive that does not answer for up to
  2 s or a checkpoint's write) or whose step fails is given up, no decider is made again under it, and the
  replica does not campaign until steps resume. A
  fenced `always` replica logs at ERROR that it decides no more until restarted.
- **The counter `aggregation.decider.decided`** is cumulative over every holding since the replica started.
- **A shard of another release refuses the decider's connection itself** (its format authenticator), before any
  `WRONG_VERSION` answer: that refusal stops the replica for good too, as `WRONG_VERSION` does (Codex's branch
  review). And the lease's expiry is judged after a renewal's answer, which can wait 5 s, and before the shards
  are polled.
- **No `ingress-endpoints` setting:** the shards' ingress comes from the replica's own shard sources
  (`market.aggregation.hosts` and each shard's base port). The decider's clients answer on streams 4280 plus
  the shard (the leader watch's are 4240, a gateway's 4260).
- **The open's body** is the asker's token then the lease token (16 bytes); a refusal is an `EPOCH_GRANT` of
  epoch 0, which fences the client with the new reason `SUPERSEDED`.
- **A release's answer counts only once shard 0's record names it** (Codex's branch review): an older identical
  state still on its way to shard 0 is not the answer. The replica keeps, in memory, the release each shard's last
  breach record names (`BreachReports.releaseReflected`).
- **Two releases of one firm and limit read in one turn of the replica** are applied as one, the later: the replica
  keeps one pending release for each firm and limit. A release clears the limit's operator levels and evaluates the
  firm at the replica's place, so a second one at the same place changes nothing (Codex's second branch pass,
  answered).
- **The release a state reflects** travels in the `BREACH_LEVEL` command's `orderId`, and in its
  acknowledgement's `executionTimestampNs` (no field is free otherwise; `receiptTimestampNs` already carries
  the operator limit). A release whose evaluation changes the state is answered by that state's own send;
  one that changes nothing by a send to shard 0 that skips the "already reported" shortcut.
- **The replica's tables** gain, in memory only (not in a checkpoint), the last breach record of each shard,
  firm and limit, a "none" state's too, for the resend rule (R1); the pending releases are in the checkpoint
  (format 6).
- **The admin answers on a cluster:** two new statuses, `ACCEPTED` (9, HTTP 202) and `UNAVAILABLE` (10,
  HTTP 503); over FIX admin, `UserStatus` 1 for done or queued and 7 otherwise.
- **The code:** `BreachReports` and `BreachDecider.applyRelease` (`market-session`); `Replica.onStep` and
  `BlockStates`' pending releases (`market-aggregation`); the lease token in `ProducerMarks`,
  `MatchingClusteredService` and `ClusterCommandClient` (`market-cluster`); `DeciderLease`,
  `EtcdDeciderLease`, `DeciderWorker`, `ReplicaDecider` and `BreachDeciderReplicaConfiguration`
  (`market-app`). The module documents have them.

### The tests, by acceptance box

1. **Only the deciding replica acts; after the lease moves the old holder's actions are refused in every
   shard; a repeat changes nothing:** `ClusterLeaseTokenTest` (a real three-member cluster: the old holder's
   state refused and the old holder fenced; its late open under a lower token refused, fencing it with no
   grant; the new holder's cancelling state sent twice cancels the firm's order once; a release echoed),
   `ProducerMarksTest`, `MatchingClusteredServiceTest` (the formats), `VenueEventEmissionTest` (the
   acknowledgements), `BlockStatesRecordsTest` (pending releases and the checkpoint), `BreachDeciderReleaseTest`,
   `DeciderWorkerTest`, `EtcdDeciderLeaseTest`, `ReplicaDeciderTest`, `BreachDecisionTest` (a gateway queues a
   release for shard 0), `BreachDeciderReplicaConfigurationTest`, the admin tests (202, 503, `UserStatus`) and
   `ManifestHostResolverAggregationTest`. End to end, `SeveralGatewaysSystemTest`
   (`theDecidingLeaseMovesAndTheNewHolderDecides`: the holder paused past its lease, the other replica takes
   it, fences it and decides; let go, the old holder decides no more; a release put in shard 0's log ends the
   level on both gateways; and the T-0587 test, now with the replica deciding).
2. **No wait on the order path:** `performance-targets.md`, "The deciding replica — T-0588 measurements":
   `MatchingClusterLatencyBenchmark` as for T-0519, four runs on each tree in turn on the laptop: p50 and p90
   within 3 µs of `master` at 1,000 and 5,000 orders a second, the p99 ranges overlapping, nothing more
   allocated. The gateway's order path is unchanged.
3. **The documents:** this ADR and its index line, ADRs 054 to 057 and 059, `architecture.md`, Feature 018,
   `observability.md`, `api-contracts.md`, the module documents, the settings catalog and `RELEASES.md`.

### Not tested

- **The release through a gateway's admin end to end:** an orchestrated cluster has no admin path to a
  gateway (#594), and no system test starts a cluster with replicas by hand. The gateway's part (queued to
  shard 0) is `BreachDecisionTest`'s, the rest is the system test's from shard 0's log on.
- **etcd itself in a unit test:** `market-app` cannot use the test harness's etcd (a dependency cycle), so the
  lease is unit-tested over a mocked client and run against real etcd by the system test.

## Tests, by acceptance box

1. **Only the deciding replica acts; after the lease moves the old holder's actions are refused in every
   shard; a repeat changes nothing:**
   - unit: the lease's campaign, keep-alive loss and re-campaign against a fake store; the decider on a
     replica's step (take-up after the fence, totals summed over producers, a release record applied
     once and only after the take-up); the gateway's `BREACH_RELEASE` sent to shard 0; the service's
     echo; the producer-id range;
   - cluster test (real shards): two decider clients with producer 4094; the second opens its epoch in
     both shards; the first's `BREACH_LEVEL` is refused in each shard and it is fenced; the same
     `BREACH_LEVEL` sent twice leaves the shards' records and the book as one;
   - cluster test: an old holder's open with a lower token, landing after the new holder's, is refused and
     fences it, in each shard; the decider's clients on their own thread through a leader change, the
     replica applying meanwhile;
   - a test where admin works (a cluster started by hand, `always` mode): a `BREACH_RELEASE` through
     gateway 2 is applied by the deciding replica and ends the level on both gateways;
   - system test (orchestrated, two replicas, two gateways): levels set by the lease holder; the holder's
     process is stopped; the other replica takes the lease, fences, takes up and goes on deciding.
2. **No wait on the order path:** `MatchingClusterLatencyBenchmark` as for T-0519 and T-0587, against
   `master`, on the laptop.
3. **The documents:** this ADR's "As built" and its line in `decisions/_index.md`, ADR 059 (section 2 and
   4's notes), ADR 054's status, ADR 055 and 057 (the producer range), ADR 056 (the token in the open),
   `architecture.md` (a replica now decides and sends), Feature 018 (the decider and its counter),
   `observability.md`, `api-contracts.md` (the release's answers), the module documents of
   market-aggregation, market-app, market-session, market-cluster and market-admin, the settings catalog
   and `RELEASES.md`.

## The choices

- **One decider for the venue, not one for each firm:** simpler, and R9 is met.
- **etcd for the lease:** it is already there, and holds the bindings; a replica group with consensus
  was rejected by ADR 055.
- **Producer 4094 for the role,** shared by every replica: the fence is per producer id, so a shared id
  is what makes a new holder fence the old.
- **A fenced replica goes on as a replica:** its other work does not depend on the epoch.
- **The release goes through shard 0's log,** not a request to the holder: any gateway can send it, no
  gateway needs to know the holder, and the replica reads it in order like everything else. #594's
  admin can send the same command.
- **The take-up waits for the replica to reach its own fence record in every shard,** so every action of
  the old holder is seen.
- **A token in the open,** the etcd create revision: the standard fencing token, which makes the fence
  independent of when an old holder's retried open lands.
- **The shards' clients on a thread of their own,** so a leader change never stalls the replica.
- **Default `off`, and the orchestrator sets `lease`:** a hand-started replica never sends to a shard
  unless told to.

## Rejected

- **A lease for each firm:** more keys and producers for no gain here.
- **Gateway 1 goes on deciding:** against ADR 054 decision 3; and no release while it is down.
- **The holder's process exits when fenced:** it would stop serving gateways for no reason.
- **The gateway forwards a release to the holder over the read-back channel:** every gateway would need to
  find the holder; the log needs no addressing.
- **The decider on a thread of its own in the replica:** the replica's tables would need locks.
