# ADR 055 — The aggregation cluster keeps each client order's record, from the shards' recordings alone

**Status:** Accepted and built (T-0539, the second half of step 2 of
[ADR 054](054-shard-log-only-truth.md); merged 2026-12-03). The design below was reviewed before it
was built (the stand-in three times, Codex twice). Where the build differs, "As built" at the end
says so. *Since T-0588 ([ADR 060](060-deciding-replica-lease.md)) one replica, which holds a lease, also decides
the venue's breach levels and sends them to the shards as producer 4094; the checkpoint is format 6, with shard 0's
pending breach releases.*

ADR 054's decision 4 says: an aggregation cluster reads every shard's output, keeps each client
order's record and the totals for risk limits, and its checkpoints are a store. This ADR designs
the first half of that: **the process, its reading, the order records and the checkpoints.** The
totals, the publications to gateways and the deciding replica are T-0522. Gateways reading their
state back is [ADR 056](056-gateways-read-state-back.md), built in T-0543 and T-0513; there are no
session marks.

**Since T-0513 a gateway asks the replica.** A gateway on a matching cluster reads its state back
from a replica before it binds an acceptor, at every start and at a takeover, and asks it for a
session's waiting reports at a Logon (ADR 056, sections 4 and 5). So a replica is no longer only a
keeper of records that nothing reads: **a gateway on a matching cluster does not start without a
ready, complete replica** (unless `market.session.read-back.allow-incomplete` is set), a Logon with
reports waiting is refused while none answers, and the orchestrator refuses a cluster manifest
with a session process and no replica. Where the text below says that nothing asks a replica yet,
or leaves a point to T-0513, that is the state when this ADR was built.

**T-0543 ([ADR 056](056-gateways-read-state-back.md), section 3) adds to what a replica keeps,**
all of it from the logs and under this ADR's rule that two replicas at the same places hold
checkpoints that are equal byte for byte:
- **An order's record** has the block in force (an accepted replace's block becomes the record's,
  which answers section 4's "what of a replace is kept"), its previous `ClOrdID` and its fills'
  value; a bust takes a fill back; **a suspended order's end entry ends its record** (section 4
  left it open for ever).
- **Beside the records:** the used `ClOrdID`s of closed orders for a retention (section 9's
  "an order that has closed"), each producer's highest order-id count and latest fence record,
  each session's state in each shard, and each session's report tail.
- **The checkpoint is version 2,** and holds all of it. The retention and the hold are in it, and
  a replica does not start from a checkpoint that was made with other values.
- **A replica answers gateways** at an endpoint of its own (section 10's readiness is one of the
  answers). There are no session marks: ADR 056 dropped them.
- The settings are in ADR 056 (`market.aggregation.gateway-endpoint`, `clordid-retention`,
  `report-hold`; and, for the gateway, `market.session.read-back.*`).

## Context

- **What exists** (ADR 041, "The output on disk" and "The client block in the log entry"): each
  member of a shard records the shard's output in its own archive, and its log. A reader by
  identity gives each output record with the entry that made it, and so with the client block of
  a new order. No process of the venue uses that reader yet.
- **What is missing:** nothing outside a gateway holds an order as its client sent it. A gateway
  that starts has only its own order-context log (which, since T-0513, a gateway on a matching
  cluster does not use: it reads its state back from a replica).
- **The user's decisions on this task** (2026-12-02, on the issue):
  - The task is attempted whole ("Attempt it all").
  - A `ClOrdID` is unique within a session ("Each session"), as Feature 004's Rule D-1 says.
  - A replica reads from followers only ("Followers only").

## Decision

### 1. The aggregation cluster is a set of replicas that do not talk about what they read

- **A replica is one process.** It reads every shard, keeps the records in memory, and writes
  checkpoints to its own directory. There may be any number of replicas. One is enough for the
  records to exist, and two for them to survive the loss of one replica's disk.
- **Replicas are not a consensus group.** Each reads the shards by itself, so two replicas pass
  through different states on the way (ADR 054, decision 4). They agree only in this sense: the
  records are a function of what was read. So **two replicas that started from the same checkpoint,
  or both from the recordings' first records, and have read each shard to the same record, hold
  the same records.** The checkpoint of such a state is the same file, byte for byte.
- **A replica decides nothing.** It sends no command to a shard and holds no lease. (The deciding
  replica of ADR 054 is T-0522's.)
- **In the process layout,** a replica is a role of its own, `aggregation-replica`, started by the
  orchestrator like the other roles, with a directory of its own. Topology A has no replica yet:
  ADR 054 leaves Topology A's design open, and its matching has no recordings to read.

### 2. Where a replica reads *(user: "Followers only")*

- **A replica reads a shard's output recording and its log recording from one member that is not
  the shard's leader.** A shard of one member is read from that member.
- **Every replica reads the same follower: the one with the highest member id that is not the
  leader, whose archive answers, and whose recording holds the replica's place.** Whether it holds it is the
  reader's own answer (ADR 041, "Reading by identity"), not a rule of the replica's: the reader
  takes a recording that starts at or before the place, and one that starts with the record
  right after it, once it has checked that record's incarnation. It answers "behind" for any
  other (a member that was started from a later snapshot).
  - **To choose a member, and for the check every 10 seconds, the answer is taken from the
    recording's first and last records,** by the reader's one rule, without a reader: a reader
    finds its place by reading the recording from its start, and one opened every 10 seconds only
    to ask would load the follower that the rule protects. A reader is opened only for a move. A follower acknowledges an entry when its archive has
  recorded it, and the archive has one thread. If each of two replicas read a different follower,
  both followers of a three-member shard would be slowed, and the leader's quorum with them. With
  one follower for every replica, the other follower stays unloaded and makes the quorum.
  - **The cost that remains:** while a shard runs on two members (one is down), the only follower
    is the one that is read, and reading can then cost latency on the order path. It is stated,
    and measured (below), not removed.
- **How a replica knows the leader:** it is a client of each shard's cluster that sends nothing
  (as the market-data processes are), and is told of each new leader. These clients are polled on
  a thread of their own, so that a long checkpoint write does not time their sessions out.
  **Until it first knows a shard's leader, a replica does not read that shard,** and so a shard
  that has no leader (two of three members down) is not read, though a follower holds its
  recording, and a replica that starts then is not ready until the shard has a leader.
- **It moves** when the member that it reads becomes the leader, or when that member's archive
  ends the replay or stops answering. It closes its reader, opens one on the next member by the
  rule above, and starts after the last record that it applied. A place is an identity, so it
  holds on every member's recording. The new member's recording may be behind the old one's; the
  reader then waits, as ADR 041 has it.
- **It goes back.** The rule is applied again every 10 seconds, not only at a move: a replica that
  left the rule's member for a short fault returns to it once it answers and its recording has
  reached the replica's place. Otherwise two replicas could stay on two followers, which is the
  load that the rule is there to prevent. A gauge names the member that is read.
- **A member that cannot serve the replica is passed by, and does not stop it:** its archive does
  not answer, it names no log recording or more than one (below), or its recording starts after
  the replica's place (R8 on that member only). **If no follower can serve it, the replica waits**
  and says so in a gauge and its log. It does not read the leader. **A replica that waits is
  not ready:** it removes its readiness file until it reads again (section 10).
- **After a replay that the archive ended early, a replica waits 100 ms before it asks again** (the member's own gap filler is not changed). A
  follower in an election stops the replays of its log and then truncates it, and the archive
  refuses the truncation while a replay is active. A reader that asked again at once could land
  between the two and make the follower's election fail. The wait narrows that window and does
  not close it: a replica's next bounded replay of the log can still land there, and the
  follower then tries its election again.
- **The log's recording is found in the member's archive,** not in its cluster directory: a replica
  is on another host. The member's recorder names it there (section 11).
- **The archive's threads are not changed.** T-0533 left this for the first readers; with readers
  on one follower there is nothing for dedicated threads to protect.

### 3. One replay of the log at most each interval

T-0520's reader opens one bounded replay of the log for each poll that delivers records. A live
reader would then open thousands a second.

- **A replay that is kept open and unbounded is not safe on a follower.** A follower's log
  recording can hold entries that are not committed, and an election can replace them. A replay
  that has run past the committed end would hand the reader bytes that the log no longer holds.
  A bounded replay to the position that an output record names is safe: a member writes an output
  record only for an entry that it has applied, and so that is committed.
- **So the replays stay bounded, and there are fewer of them.** The reader holds the records that
  it has found, and reads their entries in one replay at most once in each interval
  (`market.aggregation.log-read-interval`, 20 ms by default), or sooner when 4,096 records wait.
  A replica's records are therefore behind the follower's recording by up to that interval.
- **The entry of a new order without a block is refused,** not read as "no block by design". The
  reader gives the command's type with each entry. A new order's command with no block stops the
  reader with an error that names the entry (T-0520's branch review). No process of the release
  sends one.

### 4. The order record

- **A record is made when a replica first meets an entry with a client block:** a new order
  (block type 1) or an order that entered suspended (type 2). It holds:
  - the block's bytes, as they are in the log, and the block's version;
  - the session's `SenderCompID` and the order's current `ClOrdID` (the key, below);
  - the order id, the shard, and the identity of the first output record of its entry;
  - the producer id and epoch of the entry, since a session id in a block is one gateway's own;
  - the quantity that is open and the quantity that is done (below);
  - its state: open, or suspended.
- **A record is made once for an entry: at the first output record of that entry.** An entry's
  records share its log position. A record whose log position is that of the last record applied
  in its shard belongs to an entry that the replica has met, and makes nothing. This holds after
  a restart from a checkpoint that was written in the middle of an entry's records (a new order's
  acknowledgement, then its fill), and after a move to another member: the reader gives the entry
  again with each of its remaining records, and the checkpoint already holds the order's record.
- **It follows the order's execution reports in the shard's output,** by order id in that shard.
  Only execution reports are read (the event type 1). Other events carry other things in the same
  fields: a phase change has the instrument's id where a report has the order's. The rules, each
  with a unit test:

  | Report | The record |
  |---|---|
  | New | open = the report's leaves |
  | Partial fill | open = the report's leaves; done += the report's fill quantity |
  | Fill | done += the report's fill quantity; the record ends |
  | Replace | open = the report's leaves; the current `ClOrdID` = the replace's own; marked as replaced |
  | Cancelled, Expired | the record ends |
  | Rejected, naming no refused request | the record ends (the engine refused the order) |
  | Rejected, naming a refused request | nothing: a refused cancel or replace |
  | Bust, correction | nothing: they change a trade (T-0537) |

  - **A record ends by the report's type, never by its quantities.** An expiry and a rejection
    carry the order's quantity as leaves, and a refused cancel carries 0.
  - **The done quantity is the sum of the fills, never a report's cumulative quantity.** The engine
    reports a resting order's fill with a cumulative quantity of 0, and a replace's with the
    quantities of its command.
  - **A replace's `ClOrdID`** is in its output record, at most 64 bytes, padded. The padding is
    cut, and the bytes are taken as the block's are. The record is then found under the new key
    and no longer under the old one.
- **Three cases where the engine's reports are wrong or absent, and what a record does:**
  - **A cancel of all of a session's orders reported one order several times** (the last, once for
    each order; found by this design's review, confirmed by a test). **It is fixed in this task,**
    in the order manager: each order is reported once, by its own id. Cancel on disconnect goes this
    way (a mass cancel is one cancel for each order, and never had the fault). A cancel of all
    now takes one pooled event for each order, so a very large one can grow the order manager's
    event pool once, with its warning, where the faulty code used one event.
  - **A replace that self-match prevention cancels** is reported as a replace with nothing open,
    and no cancel (T-0541, filed from this review). Until T-0541, such an order's record stays,
    with nothing open.
  - **A suspended order's record never ends in this task.** A client's cancel of a suspended order
    changes only the gateway's store and puts nothing in the log, until T-0496 gives the cancel
    an entry (block type 3). The replica holds a record for a suspended order that its client
    has cancelled.
  - *(Not a case: an iceberg. Its resting fills are reported as partial fills with the whole
    order's leaves, and it ends with a fill. Checked with a test on 2026-12-03.)*
- **The test-only `RESET` command** clears an engine's state with no reports. Records outlive it.
  No process of the venue sends it.
- **A record that has ended is removed.** The acceptance list asks for the open orders. A gateway's
  `ClOrdID` check also needs the closed ones for a time (Rule D-1's window); that is T-0513's,
  with the read-back that uses it. Until then a replica does not know that a `ClOrdID` was used
  by an order that has closed. *(Built: a replica keeps the used `ClOrdID`s for
  `market.aggregation.clordid-retention`, T-0543, and a gateway reads them back, T-0513.)*
- **What a record does not hold:** a replace's new price and order type. The engine's report of a
  replace has the quantities only, and a replace's entry has no client block (ADR 041: "decided
  with the first reader that needs it", T-0513). So a replaced order's record is the order as
  first sent, with its current `ClOrdID` and quantities. A flag on the record says that it was
  replaced. *(Since T-0543 a gateway's replace has a block, and the record holds the order as it
  is after the replace: ADR 056, sections 2 and 3.)*
- **A report for an order that the replica has no record of is counted and passed by.** It happens
  by design: the resting side of an order older than the replica's start (below, "What is lost"),
  and reports of an order that has ended. A gauge counts them.

### 5. The key *(user: "Each session")*

- **Records are found by `(SenderCompID, ClOrdID)`,** both as bytes from the block. Two sessions,
  of one firm or of two, may use the same `ClOrdID`. A session is on one gateway at a time, so
  that gateway alone can keep the rule exact (T-0500 builds the check to match).
- **They are also found by order id within a shard,** which is how the output names an order. A
  report is never applied to a record of another shard. Order ids come from the gateway. With one
  gateway they are unique in the venue; with several they are open (ADR 054, decision 2; T-0522).
- **A clash never overwrites a record.** If a new order's key or order id is that of an open
  record, the replica keeps both orders, since both are open in an engine: the records are held
  by their first output record's identity, and the two indexes hold every record of a key or an
  id. A lookup by key then gives more than one record. The clash is logged with both identities, and
  counted in a gauge of the shard that it was met in. The count is not part of the state: whether
  a key is still open in one shard when another shard's order takes it depends on which shard a
  replica read first. A report for an order id that names two open records in one shard cannot be applied
  to either with certainty: the replica stops reading with an error. (In one shard an order id
  that is open twice is a fault of a gateway; the engine keys its own book by it.)
  - **Known cases of a clash by key:** the venue's check is today for the whole venue, so it is
    stricter than a session's, and causes none. But a `?` in a block's text can stand for a byte
    that the FIX decoder lost (ADR 041, "As built"), so two `ClOrdID`s that the session layer
    holds apart can be equal in their blocks. And a `ClOrdID` in a replace's output record is cut
    at 64 bytes. Both end with T-0508's decoders.

### 6. An instrument that moves between shards

Today's live move (ADR 041) copies an instrument's open orders to another shard, whose output then
reports them under the same order ids. ADR 054 replaces the move (step 8, T-0525).

- **A replica follows an order within the shard whose log holds its entry.** It reads each shard
  by itself, so it can read the target's reports of an order before the source's entry for it, and
  no order of reading makes that right without a rule that ties the two shards' positions.
- **So a move stops the records of that instrument from being trusted, and the replica says so.**
  When a replica reads a shard's record that it has stopped taking an instrument (the fence of a
  move), it ends the records of that instrument's orders in that shard, marks the instrument as
  **moved** in its state and its checkpoints, and counts it. Reports for those orders from the
  target shard are then reports for orders without a record (section 4). The moved instrument's
  orders that are open have no record until T-0525 builds the move that carries them.
- This is a loss of records, stated, in a case that a venue has to ask for by name (an operator
  starts a move). It is never a wrong record.

### 7. Checkpoints are a store (R10)

- **A checkpoint is one file** that holds, for each shard, the place of the last record that the
  replica applied (the record's identity, its number and its log position, and the log's first
  incarnation), then every record, then the instruments marked as moved, and the shards that
  the replica is incomplete from. Records are written in the order of their first output record's
  identity (shard, then record number), so a state has one file. **Nothing else is in the file:**
  no time, no count of the file, no member's id, and none of the gauges (reports passed by,
  clashes, moves between members), which differ between replicas that hold the same records.
- **It is written between two records,** on the thread that applies them, to a temporary file that
  is forced to disk, renamed into place, and the directory forced. The file's name holds a count that
  goes up. A temporary file that a crash left is removed at start-up.
- **A replica keeps its two newest checkpoints, and one for each hour of the last day**
  (`market.aggregation.checkpoint-history`, 24 hours by default; the hour is that of the file's
  time on disk). They are for a restore: when an operator restores a shard's log from a save, every replica's
  newest places are ahead of the fork, and its reader stops (R4). The reader's error names the fork's boundary, a log
  position of that shard. The operator then removes the replica's checkpoints whose place in that
  shard is past the boundary (a tool of the replica lists each checkpoint's places), and the
  replica starts from the newest that is left. A wrong choice is safe: the reader stops at the
  fork again. If none is old enough, see "What is lost".
  - **The history must be longer than the time between the saves that a restore can use, plus the
    time to decide on a restore.** With a save a day, 24 hours is at the edge, and the setting is
    raised. `settings.md` says so.
  - Reading stops while the file is written. That is off the order path. The time is reported in
    a gauge.
- **When:** at an interval (`market.aggregation.checkpoint-interval`, 1 minute by default), and at
  a clean stop. Not when nothing was applied since the last one.
- **The file starts with a mark and a format version, and ends with a checksum** (CRC-32C over the
  whole file before it). At start-up a replica refuses a file whose mark, version or checksum is
  wrong, or whose length disagrees, and never reads records from it. The format version also
  covers the client block's version, the output record's format and the price scale: a release
  that changes one of them raises it.
  - **A refused newest checkpoint stops the replica's start,** with an error that names the file
    and what is wrong. It does not fall back to the older file or to a cold start by itself:
    either would be a quiet loss of the records of old orders. An operator removes the file, and
    the replica then uses the older one, or copies a peer's (below).
- **Start-up, in this order:**
  1. The newest checkpoint in its directory, if it is good: load it, and read each shard after
     the checkpoint's place.
  2. With no checkpoint, **copy the newest checkpoint of a peer** (section 8), and go on as in 1.
  3. With no checkpoint and no peer that has one (and only when every configured peer has
     answered "none", not when one cannot be reached): start at each recording's first record,
     read from a follower whose recording starts at the log's first record if there is one.
     While a peer cannot be reached, the replica asks again every few seconds and says in a
     gauge and its log which peer it waits for. An operator who knows that the peer is gone
     for good takes it out of `peers`.
     If a shard's recording does not start at the log's first record, the replica marks itself
     **incomplete from** that shard's first record. The mark is in its checkpoints, in a gauge and
     in its log, and it stays.
  - A shard that the checkpoint has no place for (a shard added since) is read from its
    recording's first record.
- **A checkpoint's place that is behind what every follower keeps** makes the replica wait
  (section 2), and say so. It does not drop its checkpoint by itself. An operator removes the
  replica's checkpoints, and it then copies a peer's (2 above).
- **Fewer shards are set than the checkpoint has places for:** the start is refused.
- **A checkpoint's place of another log** (the shard's log was replaced, not restored by a fork) is
  refused by the reader ("not of this log"), and the replica stops. A restored log is a fork, and
  the reader's rule for a place ahead of a fork (R4) holds unchanged.

### 8. A replica copies another's checkpoint

- **Each replica answers requests for its newest checkpoint,** on a channel of its own
  (`market.aggregation.checkpoint-channel`). A replica that needs one asks each configured peer
  (`market.aggregation.peers`) in turn.
- **The answer** is "none", or the file in chunks, each with the file's count, its length and the
  chunk's offset. The requester writes them to a temporary file, checks the length, the mark, the
  version and the checksum, as at start-up, and only then renames it into its directory. A copy
  that stops part-way is thrown away and asked for again.
- **A peer of another format version** answers with its version, and the requester passes it by,
  and says so.
- **Among several peers** the requester first asks each for its newest checkpoint's heading: the
  places, and whether it is incomplete. It takes one that is not incomplete before one that is,
  then the one that is furthest on (the highest sum of the shards' record numbers), and passes by
  one whose place no follower's recording holds any more.
- **A copied checkpoint is tried before it is kept.** The sum of record numbers knows nothing of a
  restore: after one, a peer's checkpoint from the lost end of a log has a higher sum than
  another peer's good one from before the fork. So the requester tries the copy with readers that apply
  nothing: one for each shard, opened at the copied checkpoint's place.
  - **The trial passes** when each shard's reader has found its place and has read on, without an
    error, to the end of the recording as it was when the reader was opened. Finding the place is
    not enough: a place in the window between a restore and its fork is found, and the reader
    stops only at the fork's record after it.
  - **It fails** when a reader answers that a place is ahead of a fork or of another log, or when
    no follower's recording holds the place ("behind" on one follower only passes that member by,
    as in section 2). The copy is then thrown away, that peer's checkpoint is passed by, and the
    next candidate is copied and tried.
  - **A trial with no answer waits,** with no time limit: the place is past this follower's end (a
    good checkpoint and a slow follower, or a lost end whose fork this follower has not recorded).
    A gauge says so.
  - After a trial that passed, the readers are opened again at the places, and apply. (A replica's own checkpoint is never thrown away
  like this: section 7.) **If every peer's checkpoint is passed
  by for that reason, the peers count as having none,** and the replica starts as in section 7's
  step 3, marked incomplete: without this, the replica that an operator cleared because its
  place was behind every follower would find its peers in the same state, and wait for ever. Any good checkpoint is a state that
  some replica was in, and reading on from its places makes the records that follow.
- **The answering replica reads the file from disk** on a thread of its own, so a copy does not
  stop its reading.
- The channel is inside the venue's network, as the other channels between its processes are, and
  has no authentication of its own.

### 9. What is lost, and when

- **One replica's checkpoints lost:** nothing. It copies a peer's.
- **Every replica's checkpoints lost:** a replica starts at the oldest record that a member keeps.
  It has a record for every order whose entry is in the kept log. **The client half of an order
  older than the kept log is lost:** its `ClOrdID`, account and the order as sent. The order is
  still in the engine and still trades. Its reports are passed by. It can be cancelled by an
  operator, or by its order id. Every replica is then marked incomplete.
  - Until the output has a retention time (T-0524: built, `market.cluster.output-retention`, off by
    default) and pruning is turned on (it is off by default), a member keeps its whole log, and nothing is lost in this case either.
- **A replica that is stopped for longer than the members keep their output** cannot read on from
  its checkpoint. It waits and is not ready (section 2), until an operator removes its
  checkpoints; it then copies a peer's. If no peer has a checkpoint that a follower still holds
  the place of, this is the case above.
- **A shard's log restored from a save that is older than every replica's oldest checkpoint**
  (a day, by default): no checkpoint is at or before the fork, so the replicas' checkpoints are
  removed, and this is the case of every checkpoint lost, above.
- **An upgrade that changes the checkpoint's format:** every checkpoint is refused, and the
  operator removes them: every checkpoint lost, above. **An upgrade that makes the shards'
  directories again** (every change of a shard's format so far): the places are of logs that are
  gone, and the open orders with them; the replicas' checkpoints are removed with the shards'
  directories. `RELEASES.md` says which a release is.
- **An instrument that moved** (section 6).
- **Not lost, but wrong until their tasks:** the record of a replace that self-match prevention
  cancelled (T-0541), and of a suspended order that its client cancelled (T-0496); section 4.

### 10. Ready, and behind

- **A replica that waits for a follower that can serve it** (section 2) **removes its readiness
  file,** and a gauge gives the reason (no archive answers, no log recording named, the place is
  behind every follower) and for how long. It writes the file again when it reads again. A
  process that asks the replica for records must not trust a copy that has stopped moving.
- **A replica is ready** when, for every shard, it has once applied every record that the member's
  recording held when the replica opened it. It then writes its readiness file
  (`market.readiness-file`, as other roles do). A replica that is marked incomplete is ready too,
  and says in the file that it is incomplete.
- **Gauges, for each shard:** the member that is read, the number of the last record applied, the
  age of the last entry applied, the records that wait for their entries, the moves between
  members. For the replica: the open records, the reports passed by, the clashes, the moved
  instruments, the last checkpoint's count, size and time to write, and whether it is incomplete.
- **A reader that stops with an error** (a refused entry, another log, a place ahead of a fork,
  two records of one order id) stops the replica's reading of **every** shard and its checkpoints, and
  the readiness file is removed. A replica that went on with one shard missing would hold records
  that no set of positions describes. The process stays up, with the reason in a gauge and its
  log, for an operator.

### 11. What the shard's members change

- **The log's recording is named in the member's archive.** Today only the cluster's own files on
  the member's host say which recording is the log, and the archive has no place for a note. So
  the name is a recording: the member's recorder, which already reads those files, makes an
  empty recording on a stream of its own (4202) whose channel's alias holds the log recording's
  id, when the archive has none for the current id. A marker for another id (the member was
  seeded again) is removed from the archive first.
  - **A reader** lists the markers. With one, it describes the recording that the marker names and
    checks that it is a recording of the cluster's log stream. With none or several, or a failed
    check, it passes the member by (section 2).
  - Whether Aeron Archive 1.51 records a stream that never carries a message as an empty
    recording is checked first in the build. If it does not, the marker carries one message.
- **The reader gives the command's type with an entry,** and refuses a new order without a block
  (section 3).
- **The reader can hold records between log reads** (section 3). The existing way of reading, one
  replay for each poll, stays for the tests and tools that use it.
- **The format of a member's directories goes from 3 to 4,** because of the engine's fix (section
  4). A log that the old build wrote holds, for a cancel of all of several orders, output records
  that name the last order each time, and the fixed engine makes other records from the same
  entries. A member's recording and a replay of its log would then disagree, and so would two
  replicas. A member of this build refuses a directory of format 3, as each earlier step's build
  refuses the one before, and the upgrade needs new cluster directories. No release was made
  from format 1, 2 or 3 (the release hold). `RELEASES.md` says so.
- Nothing else changes in the matching service, its thread, the entry or the output record: the
  protocol's format and the snapshot's version stay.

## Settings

| Setting | Default | |
|---|---|---|
| `market.aggregation.dir` | none; required | The replica's directory: its checkpoints |
| `market.aggregation.shards` | 1 | How many shards it reads |
| `market.aggregation.hosts` | none; required | The host of each cluster member, by member id, as `market.cluster.hosts` |
| `market.aggregation.[shard-n.]base-port` | none; required | Each shard's cluster base port, as `market.cluster.[shard-n.]base-port` |
| `market.aggregation.checkpoint-interval` | 1 minute | Section 7 |
| `market.aggregation.log-read-interval` | 20 ms | Section 3 |
| `market.aggregation.checkpoint-endpoint` | unset: the replica answers no peer | Section 8: where it answers a peer's request for a checkpoint |
| `market.aggregation.peers` | empty | The other replicas' checkpoint endpoints |
| `market.aggregation.checkpoint-history` | 24 hours | Section 7: how long one checkpoint an hour is kept |
| `market.aggregation.aeron-dir` | Aeron's default directory | The replica's media driver |
| `market.aggregation.replay-endpoint` | none; required | Where the members' archives send replays: this host and a port. The output's and the log's replays use two streams on it, for each shard |
| `market.aggregation.archive-response-endpoint` | this host, any port | Where the members' archives answer |
| `market.aggregation.egress-endpoint` | this host, any port | Where the shards' clusters answer the client that follows the leader |
| `market.readiness-file` | unset | Section 10 |

A member's archive and ingress are found from `hosts` and the base port by the member's port layout,
as a matching member finds its peers. Every setting is in the settings catalog.

## Consequences

- **A new kind of process and a new store.** ADR 054 counted both.
- **A replica's memory grows with the open orders:** a record holds the block (up to 1,864 bytes,
  about 250 for an ordinary order) and about 100 bytes more. 1,000,000 open orders need about
  half a gigabyte, and a checkpoint of that size. With the history (two and one an hour for a
  day), a replica's directory then holds up to 26 of them: over ten gigabytes.
- **A checkpoint is written whole.** At 1,000,000 records that is hundreds of megabytes each
  interval. A checkpoint of changes only is left until a measurement asks for it.
- **A replica finds its place by reading the recording from its start** (ADR 041, "Reading by
  identity"). An index is T-0524's. *(T-0524 left it: a starting place for every reader is T-0604's; ADR
  063, section 1, rule 6.)*
- **Two decisions are left to T-0513,** which is the first user of the records: how long a closed
  order's `ClOrdID` is kept, and what of a replace is kept. *(Both decided in ADR 056: 10 minutes
  by default, and the replace's block.)*

## What is measured

On the development laptop, with `MatchingClusterLatencyBenchmark`, as T-0533 and T-0520 measured:
acknowledgement latency at 1,000 and 5,000 orders a second with a reader that follows the highest
follower as a replica does, against the same build with no reader, run in turn. And the same with
one follower stopped, so that the reader reads the only follower. The results are in
`performance-targets.md` ("A replica's reads") and under "As built" below.

## Tests that the acceptance list asks for

| Box | Test |
|---|---|
| 1. Every open order's record, compared with what the gateways sent | A system test over the FIX wire on an orchestrated venue with a matching cluster and a replica, with several sessions. The test works out the orders that are open, and their quantities, from what it sent and from how those orders must match, **not from the reports that the venue sends** (a wrong report would make the same wrong list), and **the replica's checkpoint must hold exactly that set, in both directions:** a record for an order that has ended fails it, and so does a wrong quantity. The cases: resting orders hit several times, a replace, a replace that fills whole, an IOC's remainder, a FOK that does not fill, a triggered stop, an iceberg, a cancel, a session with several orders on one instrument that disconnects (cancel on disconnect), and a suspended order. A cluster test does the same against a client of the cluster, with two shards |
| 2. A reader anywhere in the kept output reads every block | A cluster test seeds a member by hand so that its recording and its log start late (as T-0520's prune test does: no procedure of the venue seeds a member, and the rules never prune log that kept output points into), prunes it as far as ADR 041's rules allow, starts a replica with no checkpoint and no peer on it, and checks that every record from the recording's first on has its entry, and that the replica is marked incomplete from there |
| 3. Equal positions, equal records. A lost checkpoint is copied | Two replicas read the same shards at different paces and from different members. Stopped at the same places, their checkpoints are equal byte for byte. One of them is stopped and started in the middle of an entry's records (after a new order's acknowledgement, before its fill), and is equal again. Then one replica's directory is emptied: it copies the other's checkpoint and reads on, and the two are equal again. A copy cut part-way is thrown away. Of two peers, the complete and furthest one is taken |
| 4. A good-till-cancel order older than the kept log | A cluster test: an order, a checkpoint, then every member is seeded by hand so that its recording and log start after the order's entry and at or before the checkpoint's place, then a restart of every replica. The record is there, and its fill, sent after the restart, ends it. The documents state what is lost without any checkpoint |
| 5. An older format is refused | Unit tests: a file of another version, a wrong mark, a wrong checksum, a short file. A start-up test: the replica refuses to start and names the file |
| also | The order manager's test that a cancel of all reports each order once (it fails on `master`). Unit tests of the records: each row of section 4's table, a phase change that is not read as a report, a clash by key and by order id, a move's fence, a report with no record. A member whose recording starts after the place is passed by, and the replica waits when no follower holds it. The return to the rule's member. A restore: the reader stops at the fork, and the replica starts from an older checkpoint. The move between members when the leader changes, and when a member stops. The refusal of a new order without a block |

## Rejected

- **Replicas as a consensus group** (a replicated log of what was read): the shards' logs are
  already the truth, and a second log of them is a second truth.
- **One replay of the log kept open:** unsafe on a follower, above.
- **Reading the leader, with threads of its own for the archive:** the user chose followers.
- **Following a moving instrument across two shards:** it needs a rule that ties two shards'
  positions, and T-0525 replaces the move.
- **Falling back to an older checkpoint or a cold start when the newest is refused:** a quiet loss.
- **The checkpoint in the member's archive, or copied by an operator:** the first puts an
  aggregation store on a matching member's disk; the second makes R10 a manual step.

## As built (T-0539)

Where the build is the design, it is not repeated here. The classes are in
`docs/tech-design/modules/market-aggregation.md` and `market-cluster.md`, section 7.

- **The module is `market-aggregation`.** It has no Spring and no `io.aeron.cluster` import; it reads
  through `market-cluster`'s readers. `market-app` runs a replica as the role `aggregation-replica`.
  The orchestrator knows the role (`AGGREGATION_REPLICA`, only with a matching cluster): it gives a
  replica the directory `<transport root>/aggregation/<host>`, two ports of its own by its place
  among the replicas (from the deployment's Aeron base port + 3500: replays, and a peer's requests),
  and the other replicas as its peers.
- **A deploy does not wait for a replica to be ready** (a finding of the branch review). A replica
  with no checkpoint waits for every peer to answer, and a deploy starts processes one at a time
  and waits for each one's readiness: the first replica of a new deployment would wait for a peer
  that the deploy had not started, and the deploy for that replica. So the orchestrator gives a
  replica no readiness file and waits only until it runs; `aggregation.replica.ready` says when it
  reads. A replica still writes `market.readiness-file` if it is given one. The first test over
  the FIX wire did not show the fault: its two hosts share an address, and with ports by role each
  replica's peer was itself.
- **Records are kept by the replica's own number for a shard,** its place in the settings. The shard
  number inside an output record is the cluster's own; it stays in the place, which the reader
  finds its record by, and is used for nothing else.
- **Each connection has an answer stream of its own** (a finding of the build). A replica is the
  first process that is a client of several members' archives at once. With one channel and stream
  for every archive's answers, one connection took another's, and the reader of shard 0 was handed
  shard 1's records: the test on two shards showed it. Each archive connection now has its own
  stream, and so has each shard's cluster client. **A gateway that is a client of several shards
  uses one egress channel for all of them** (`ShardedClusterTransport`); whether it can take another
  shard's replies was not looked at here, and is a point for T-0513 and T-0522. *(Settled in
  T-0543: each shard's client of a process has an answer stream of its own, ADR 056, "Section 1 as
  built".)*
- **The marker holds one message,** the log recording's id. The design left open whether Aeron
  records a stream that never carries a message; a marker with a message does not depend on it.
- **"Caught up" is read from the replay:** a shard has been caught up with once the replay has
  passed the position at which the first member's output recording ended when it was opened, and
  no record waits for its entry.
- **The history counts back from the newest checkpoint's time on disk,** not from a clock: the
  venue's clock can be a simulated one, and the files' times are the file system's.
- **The block's bytes in a record are written again from the decoded block,** by the block's one
  codec, which writes one layout for one order. The tests compare them with the bytes that were
  sent.
- **Each shard's leader is followed on a thread of its own** (a finding of the branch review). On
  one thread, a shard without a leader, whose connect waits for minutes, kept the other shards'
  clients from being polled: their sessions would time out and an election go unseen. A leader
  that its client has not vouched for in 2 seconds counts as not known.
- **A reader on another host subscribes once, before it asks for its first log replay, and keeps
  the subscription** ("What was measured"). So every ended replay's image lingers on the reader's
  media driver for the driver's image liveness timeout: several hundred sparse files of three log
  terms each at fifty log reads a second. The branch review asked for a subscription for each
  replay, closed after it; that was built, measured at milliseconds at p99 on the benchmark's order
  path, and taken out again. A replica's media driver wants a short image liveness timeout.
- **A copy that did not arrive whole is asked for again;** only a checkpoint that is refused, or
  whose trial fails, is passed by. (The design said so; the first build started cold.) A round of
  asking ends at the first copy that fails, so a worse peer's checkpoint (an incomplete one, or one
  less far on) is never taken because a better one's copy failed once. **The cost: a best-ranked
  peer whose copy fails every time (a bad disk, a host too slow for the copy) keeps the replica
  waiting,** though another peer could serve it. The replica names that peer in what it waits
  for, and an operator takes it out of `peers`, as for a peer that does not answer.
- **`CheckpointPlacesMain <the replica's directory>`** is the tool of section 7: it lists each
  checkpoint's file with its place in each shard, and changes nothing.
- **A member that cannot name its log's recording goes on recording its output,** and tries again
  every 5 seconds (`matching.cluster.log.name-failures`).
- **Three findings of Codex's review of the branch,** each fixed:
  - **A shard is not caught up while its reader still looks for its place.** A follower whose
    recording ends before the checkpoint's place was read to its end with nothing found or checked,
    and counted as caught up: a replica could have written its readiness file, and a copy's trial
    could have passed, on nothing. Such a reader now waits (`PLACE_AHEAD`), and the replica is not
    ready.
  - **A follower whose replay fails though its archive answers is passed over for 30 seconds,** so
    that the next follower is tried, and a reader that is open is closed only once its replacement
    serves. In a shard of three members with one down, the only follower left is then not read for
    up to 30 seconds after its replay ends; a shard of one or two members has no other follower,
    and is tried again after a second.
  - **Only the replica writes its readiness file.** The application's general writer wrote it at
    start-up for every role but a matching member.
- **Codex's second review of the branch,** each finding fixed:
  - **A member that stops answering in the middle of a batch is moved away from.** A timeout of a
    request for a log replay was not one of the reader's own errors, and stopped the whole
    replica. The member's failures (no answer, a replay that ends, a recording that no longer holds
    the place) now move the reader; what the recordings themselves say (a refused entry, another
    log, a place ahead of a fork) still stops the replica.
  - The gauges are published every turn, not only when a poll reads something new; a clash by key
    at a replace is logged and counted as one at a new order is.
- **Codex's final review of the branch,** four smaller findings, each fixed:
  - A reader that is open is moved to a member only when that member's **output** recording holds
    the place's record (read from its last term), not when its log is recorded that far.
  - A member that was just opened counts as waiting until its replay has arrived and found the
    place, so a replica is not ready across a move on the strength of the member before.
  - A copy's trial passes only when every shard is, at the same time, caught up with on a reader
    that serves it.
  - A readiness file of an earlier run is removed before the checkpoint is loaded, so it does not
    outlive a start that is refused.
- **The trial of a copied checkpoint uses the replica's own shard reader,** with a handler that
  applies nothing. It therefore also reads the entries, from the checkpoint's places on.
- **A connection to a member's archive that does not answer holds the applying thread for up to
  2 seconds,** and with it the reading of the other shards. It happens when the rule is applied to
  a member that is down: at a move, and every 10 seconds while the rule's first member is down.
- **A copy of a checkpoint** is asked for on stream 4210 and answered on 4211, in chunks of 32 KiB.
  The answering replica handles one request at a time.
- **The engine's fix** (section 4) is in `OrderManager.processCancelAll`: each cancelled order's
  report is copied into a pooled event. Only cancel on disconnect sent that command. **A member's
  directory format is 4** (section 11).
- **The harness fault T-0540** (a test JVM that exits with status 255) has its cause on its issue:
  a cluster client that a failed test left open when its media driver shut down. A new test here
  reproduced it until it closed its client.

### What was measured

On the development laptop, 2026-12-03 ([`performance-targets.md`](../performance-targets.md), "A
replica's reads"), with the benchmark's reader in the measuring JVM:

- **A following reader keeps up with a shard at 5,000 orders a second** (about 10,000 records a
  second): it read every record of each run and none waited at the end. **It did not at first.** The
  runs found two faults: it read the log once for each 64 records, and each read of the log
  subscribed after it had asked for the replay and waited a tenth of a second for the replay's next
  set-up frame. A following reader now takes all that has arrived, up to what it may hold, before
  it reads the log, and a reader on another host subscribes once, beforehand, and keeps the
  subscription. No test had shown it, and none does yet: the tests wait for a replica after the
  orders have stopped.
- **At 5,000 orders a second a reader on the spare follower costs about 9 µs at p50 and 14 µs at
  p90;** p99 is inside the spread of the runs without one.
- **At 1,000 orders a second the tail is worse with a reader** (p99 of 0.8 to 8.1 ms against
  0.53 ms), on the spare follower as on the only one. **The cause is not established:** the reader
  shares the laptop's cores with the members and the measuring client. So section 2's reasoning,
  that a reader on the spare follower leaves the order path alone, **is neither shown nor refuted
  by these runs.** It needs a run with the reader on another machine.

### The tests, by acceptance box

| Box | Test |
|---|---|
| 1 | `AggregationReplicaSystemTest` over the FIX wire: an orchestrated venue with a matching cluster and two replicas as processes. Two sessions; a resting order hit twice, a replace, a replace that fills whole, a cancel, an IOC and a FOK that find nothing, an iceberg, a stop that a trade triggers, three orders ended by cancel on disconnect, and a suspended order. The expected set and quantities are worked out from the script. `ReplicaClusterTest` does the same against a client of the cluster, on two shards |
| 2 | `ReplicaSeededMembersTest`: every member seeded by hand and pruned on request; a replica with no checkpoint reads every block from the oldest kept record on, and is marked incomplete. Its only peer's checkpoint is of a place that no follower holds any more: the copy's trial refuses it |
| 3 | `ReplicaClusterTest`: a second replica copies the first one's checkpoint, both read on, and at the same places their checkpoints are equal byte for byte. `RecordApplierTest`: a restart from a checkpoint written in the middle of an entry's records gives the same bytes as no stop. `CheckpointCopyTest` (over Aeron) and `CheckpointClientTest`: a copy of many chunks, the complete peer before the furthest, a peer with none, a silent peer waited for, a peer of another version, a checkpoint gone between its heading and the copy, a chunk out of place |
| 4 | `ReplicaSeededMembersTest`: the replica that kept its checkpoint still has the old order, as sent, after every member has lost that order's entry; its fill ends the record. "What is lost" is section 9 |
| 5 | `ReplicaStartTest` and `CheckpointFileTest` |

### Not tested

- **A restore of a shard's log with a replica running.** The reader's stop at a fork is T-0533's
  and is tested there; that a replica then starts from an older checkpoint of its history is not
  run end to end.
- **A copied checkpoint from the lost end of a restored log,** and the next candidate being taken
  after a refused one. (A copy whose place no follower holds is refused by its trial in
  `ReplicaSeededMembersTest`, where the replica then has no other peer.)
- **A member that is passed by because its recording starts after the place, while another
  follower holds it.** That every follower is behind is tested (the replica waits, is not ready,
  and keeps its checkpoint).
- **A follower whose replay fails while its archive answers:** that it is passed over, that the
  next follower is then read, and that a reader that is open stays when its replacement cannot be
  opened. No way was found to make a real member's replay fail while its survey succeeds.
- **A shard without a leader beside a shard with one,** and a replica through it.
- **A copy between two replicas that the orchestrator deployed.** The orchestrated test's replicas
  both start with no checkpoint; the copy between replicas is tested on clusters in the build.
- **That a replica keeps up while a shard trades.** The benchmark's reader does (above); no test of
  the venue fails when a replica falls behind.
- **A power loss** around a checkpoint's write: no test here can cut the power.
- **A replica in Topology A:** there is none (section 1).
