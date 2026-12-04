# ADR 052 — Each FIX version has its own order-entry session, and a participant with open orders cannot be moved between versions

> **Changed by [ADR 056](056-gateways-read-state-back.md) (ADR 054 step 3; built in T-0513, 2026-12-03).** Session replication is removed, and with it section 4's restriction: every gateway has FIX 4.4 and FIXT.1.1, and a session for each version. On a matching cluster a gateway recovers its order contexts by reading them back from an aggregation replica, not from their log, and its order-entry sessions are kept in working files that are new at every start: a session there has no saved numbers or messages to go on with. Topologies B and C are as this ADR describes.

**Status:** Accepted (2026-11-30). Decided in T-0182 (#182), which built it, by the user's decisions
recorded on the issue. The rules in full are in Feature 040's design, §6.2. It amends ADR 020 and
ADR 048 (the order of a restart's recovery).

## Context

T-0182 adds FIX 5.0 SP2 order entry over FIXT.1.1, beside FIX 4.4. A participant's dialect is a
setting, so it can be changed between restarts.

Artio keeps a session's sequence numbers and archived messages by its key, which was the venue's
CompID and the participant's. It answers a resend request with the archived messages, in the version
they were sent in. A participant moved from FIX 4.4 to SP2 would go on with its FIX 4.4 session: its
resends would carry FIX 4.4 messages on a FIXT.1.1 session.

## Decision

### 1. The version is part of the session's key

An order-entry session's key is the venue's CompID, the participant's
CompID and the `BeginString`. A participant has a session of its own, with its own numbers and archive,
for each version it has used. The key is the venue's own `SessionIdStrategy`, on the order-entry
engine and its library. The version is taken from the Logon's `BeginString` alone, and is never sent.

- A participant's **current dialect** is its mapped one, if it can be used, or else the default. Only its
  session in that dialect's version is looked up, held offline and sent reports. Its sessions in
  other versions stay in the engine, with their messages.
- A session whose version is not its dialect's is **refused**: nothing is decoded or sent on it, and it is
  logged out with `SESSION_VERSION_MISMATCH`.
- The daily reset resets a participant's session in every version. The sessions awaiting their first
  Logon after it are kept by CompID and version.
- Drop copy keeps Artio's own key. It is FIX 4.4 only, and is served on its own port only.

### 2. The session store says which key format it has

Artio opens a store whose keys it cannot read as an empty one, with no error. So `market.persistence.session-path`
has a `session-format` marker, checked before anything in it is created or opened. Start-up is
refused, and the store not changed, if `engine`, `archive` or `sequence-resets` has data and the
marker is missing, unreadable or another format's. A store with no data is marked. Before 1.0.0 an
old store is not converted: it is moved aside, once, at the upgrade.

### 3. A participant with open orders cannot be moved, until #492

It has no session in the new version before its first Logon there, so reports made until then could
be lost. A start-up is refused, for everyone, if a participant has an open order and a saved session
in another version, and none in its current one. Undoing the move and starting again loses nothing,
because of the order of the recovery:

1. `OrderContextRecovery` replays the order contexts, brings their fill state up to the last event
   reported, and makes the check. The order-entry and FIXP acceptors' binds, and the outbound and RFQ
   pollers, wait for it. So at the check nothing has been held, bound or sent, and neither reported
   position has moved.
2. The RFQ response poller is created, where there is one, and catches up.
3. `SessionContextRecoveryHook` applies the last-trade updates that step 1 kept back, records the
   rebuilt fill states and moves `rebuild-from`. Only then may the outbound poller read. It then recovers the good-till-date orders and opens the Logon gate.

The updates wait because, with a `LAST_TRADE` reference, the price band uses the price that was updated
last. Before, RFQ's catch-up came first, so a rebuilt order fill's price was used, and it still is.
The updates are only in memory. If the fill states were recorded, or `rebuild-from` moved, before the
check, a refused start would lose them: the next start would not read those fills again.

### 4. Not with session replication, until #491 (removed by T-0513)

*As decided:* a process with `market.session.replication.enabled` kept Artio's own key and had no
FIXT.1.1 dictionary. SP2 as its default dialect refused start-up. A mapping to SP2 was warned of,
and its Logons were refused.

**This restriction is gone.** T-0513 removed session replication (ADR 056, section 7): the setting
no longer exists (a process that is given it does not start), and every gateway, a cluster's
active and its cold spare too, has FIX 4.4 and FIXT.1.1 with the key of section 1.

## Consequences

- Moving a participant is a change of its mapping and a restart. It closes its orders and collects its
  old session's reports first. It can be moved back, and goes on with its old session's numbers.
- After a restart, the order-entry port opens only once the saved orders are recovered and the
  check has passed.
- **What the check does not cover:** a process that does not keep both its sessions and its orders;
  activity other than open orders (RFQ, and later reports on closed orders); a move back to a version
  with a saved session, after which a Logon that starts afresh loses the reports made before it; and
  a cold spare, so nobody may be moved by a takeover. (On a matching cluster, since T-0513, no
  process keeps its sessions across a start, and a participant's waiting reports come from a
  replica's tail at its Logon, whatever its version: ADR 056, section 5.)
- An order that matching never received (#405) stays open after a crash, and blocks its participant's
  move until #405 is fixed. The log has the order ids.

## Rejected

- **One session for every version, with its archive cleared at a move:** the reports not yet collected
  would be lost.
- **Refusing to change a participant's version at all:** it could never move to SP2 under its own
  CompID.
- **A private folder for each process:** the roles share logs, so it does not say whose data is whose.
- **Making the new session at start-up and keeping reports in it:** left for #492, with what it needs.
