# CM-34 Dive: AdminCommandRouter Routing Table Omits Feature 020 Types 12, 13, 14

> Date: 2026-03-20
> Source: docs/tech-design/synthesis.md (2026-03-19 second pass)
> Severity: Tier 1 — Must Fix Before Implementation

---

## 1. Issue Statement (as recorded in synthesis)

`market-admin.md §3` `AdminCommandRouter` routing table lists routing rules for
`AdminCommandType` values: 1–9 (sequencer layer), 10–11 (session layer), 20–22
(matching layer), 23–25 (session layer). Feature 020 adds `AdminCommandType`
values 12 (`BLOCK_TARGET`), 13 (`UNBLOCK_TARGET`), and 14 (`QUERY_BLOCKED`) to
the session layer. None appear in the `AdminCommandRouter` routing table. The
router will have no case branch for types 12–14 and will either drop the command
silently or route it to a default/error handler.

---

## 2. Actual State (re-read 2026-03-20)

The synthesis description is **accurate but understates the scope**. The gap
spans six locations across three files — not just the one routing table.

### 2.1 What Feature 020 design.md defines correctly

`docs/system-design/features/020-kill-switch/design.md §AdminCommand Extensions`
already contains the complete, authoritative definition:

```
| Value | Name           | Route            |
|-------|----------------|------------------|
| 12    | BLOCK_TARGET   | Session (direct) |
| 13    | UNBLOCK_TARGET | Session (direct) |
| 14    | QUERY_BLOCKED  | Session (direct) |
```

It also defines the four new REST endpoints and four new FIX UserRequestType
values (8=UnblockSession, 9=UnblockFirm, 10=UnblockAccount, 11=QueryBlocked).
The design is complete. The gap is **propagation**.

### 2.2 Full gap inventory

| Gap | File | What's missing |
|-----|------|----------------|
| G-1 | `market-admin.md` — AdminCommandRouter data structures | Field comment `// for command types 10–11, 23–25` is missing 12, 13, 14 |
| G-2 | `market-admin.md` — AdminCommandHandler interface Javadoc | `types 1–11` range for HA fencing is missing 12, 13 (both are state-changing) |
| G-3 | `market-admin.md` — AdminFIXTranslator fromUserRequestType() Javadoc | Vendor values 8–11 (UnblockSession/Firm/Account, QueryBlocked) are absent |
| G-4 | `market-admin.md` — AdminRestController key methods | Missing 4 @PostMapping/@GetMapping methods for unblock and query-blocked |
| G-5 | `feature 021 requirements.md` Rule AD-9 — AdminCommand type enum | Types 12, 13, 14 absent from the canonical type table |
| G-6 | `feature 021 requirements.md` Rule AD-7 — REST endpoints | 4 unblock + 1 query-blocked endpoint rows absent |
| G-7 | `feature 021 requirements.md` Rule AD-6 — FIX message mapping | UserRequestType 8/9/10/11 rows absent |
| G-8 | `feature 021 requirements.md` Rule AD-15 — HA fencing | `types 1–11` should include 12, 13 |
| G-9 | `feature 021 design.md` — command router pseudocode | BLOCK_TARGET, UNBLOCK_TARGET, QUERY_BLOCKED cases absent from the switch |

No G-10: the type definitions and routing direction are unambiguous in Feature
020's design.md. There is no design disagreement to resolve.

---

## 3. Deep Explanation of the Issue

### 3.1 The Two-Step Kill Switch Protocol

Feature 020 uses a two-step protocol to eliminate the race window between
blocking and order cancellation (Rule KS-14):

```
Step 1: BLOCK_TARGET    → Session layer (direct, types 12)
         KillSwitchRegistry.block(scope, id)
         Send TradingSessionStatus notification
         Return OK to admin process

Step 2: KILL_SWITCH_*   → Sequencer (types 7/8/9)
         OrderManager.cancelAll*(scope, id)
```

Step 1 **must complete before Step 2 is sent**. This means `BLOCK_TARGET` is
routed **directly to the session layer** — it does not go through the sequencer.
This is architecturally important: the blocking check happens in
`PreTradeValidator` step 0 (in the session layer), while the order cancellation
happens in the matching layer after sequencer assignment. The sequencer cannot
apply the block because it has no knowledge of `KillSwitchRegistry`.

`UNBLOCK_TARGET` (type 13) follows the same direct-to-session path: blocking is
purely a session-layer concern; the matching layer has no concept of a blocked
target.

`QUERY_BLOCKED` (type 14) is a read-only query against `KillSwitchRegistry` state.
Like all other session-layer queries (types 23–25), it routes directly to the
session process.

### 3.2 Why the Gap Occurred

Feature 021 (`market-admin.md` and `feature-021/requirements.md`) was written
first. Feature 020 (Kill Switch) extended the admin API by adding three new
command types and four new endpoints. Feature 020's design.md correctly documents
these extensions in a dedicated `§AdminCommand Extensions` section. However, the
canonical authoritative tables in Feature 021's requirements.md and market-admin.md
were not updated to absorb Feature 020's additions.

The result is a four-document divergence:
- Feature 020 design.md: **knows** about types 12/13/14
- Feature 021 requirements.md: **does not know** about types 12/13/14
- Feature 021 design.md: **does not know** about types 12/13/14
- market-admin.md: **does not know** about types 12/13/14

### 3.3 Runtime Consequences

If implemented as-is, `AdminCommandRouter.route()` receives a command with type
12, 13, or 14 and has no matching case. The consequences depend on the switch
implementation:

1. **Silent drop**: If the router has a default no-op case, the command is silently
   ignored. `BLOCK_TARGET` is never delivered to the session layer; the operator
   believes the kill switch fired, but no block was applied. Orders continue to
   arrive from the target. The kill switch silently fails its primary purpose.

2. **Exception**: If the router throws `UnknownAdminCommandException` (or similar),
   the operator receives an error response but no explanation of what type 12 means.

3. **Wrong target**: If the router has a fallthrough to a default transport, the
   `BLOCK_TARGET` command might be routed to the sequencer — where it would be
   stamped with a sequence number and appended to the matching log, causing
   `AdminCommandProcessor` in the matching layer to receive a command type it does
   not handle.

All three outcomes are silent failures from the operator's perspective: the kill
switch appears to succeed (the REST API returns before the matching layer's
cancellation completes) but the block never takes effect.

### 3.4 Why BLOCK_TARGET and UNBLOCK_TARGET Require HA Fencing

The `AdminCommandHandler` Javadoc currently says fencing applies to
`types 1–11`. This range must include 12 (`BLOCK_TARGET`) and 13
(`UNBLOCK_TARGET`):

- **BLOCK_TARGET**: Adds an entry to `KillSwitchRegistry`, blocking order entry
  for a target. If the passive standby applies this, it diverges from the primary
  (the primary's registry would not have the block). When a failover occurs, the
  new primary would incorrectly allow order entry from the blocked target.

- **UNBLOCK_TARGET**: Removes an entry from `KillSwitchRegistry`. Same divergence
  risk: a passive standby that processed an unblock would differ from the primary.

`QUERY_BLOCKED` (type 14) is read-only and may be served by any process
regardless of lease state — consistent with all other read-only queries
(types 20–26).

---

## 4. How Similar Systems Handle This

### CME iLink 3 / Admin Message Routing

CME iLink 3 uses a centralized `AdminMessageRouter` class (functionally identical
to `AdminCommandRouter`) as the single authoritative routing dispatch point. When
CME added risk control messages (session-level throttle commands) in later iLink
versions, the routing table update and the API spec update were done as a single
coordinated change. CME's internal review process requires that any new message
type added to the iLink specification simultaneously updates the routing table.
The "routing table as single source of truth" pattern directly applies here.

### FIX Orchestra (FIX Protocol Standard for Machine-Readable Specs)

FIX Orchestra solves exactly this problem structurally: each message type
definition in the Orchestra XML carries `<workflow>` annotations (source actor,
destination actor, response message type). Routing is co-located with the message
definition — there is no separate routing document that can diverge. A system
adopting Orchestra-style spec discipline would place the routing annotation next
to the type definition (as Feature 020's design.md does) and treat that as the
single authoritative source.

### NASDAQ OUCH 4.x (Risk Control Commands)

NASDAQ's OUCH administrative extensions added session-level risk control messages
(e.g., `SetMaxOTR`, `SetDailyLimitMessage`) in OUCH version 4. Each new message
type was added to the OUCH specification's single flat table that contains both
the message definition and the routing path (session vs. order book vs. risk
management). No separate routing document existed to diverge from.

### Eurex ETI Admin Session

Eurex ETI defines admin message routing in the same specification document as the
message catalogue. When new administrative message types were added (e.g.,
`InformationRequest` subtypes for risk checks), the ETI spec was updated atomically —
the message type and its routing destination were always co-located.

### Key Lesson

All production systems co-locate message type definitions and routing rules in the
same authoritative document. The underlying issue here is that Feature 021's
requirements.md is the canonical type registry, but Feature 020's extensions live
in Feature 020's design.md rather than being propagated back into Feature 021's
registry. The fix is to merge Feature 020's additions into Feature 021's canonical
tables.

---

## 5. Recommended Fix

The design is complete. The fix is pure propagation. Nine targeted edits.

### Fix G-1: market-admin.md — AdminCommandRouter field comment

**Current:**
```java
private final AdminTransport sessionTransport;     // for command types 10–11, 23–25
```

**Corrected:**
```java
private final AdminTransport sessionTransport;     // for command types 10–14, 23–25
```

### Fix G-2: market-admin.md — AdminCommandHandler interface Javadoc

**Current:**
```java
 * <p>For state-changing commands (types 1–11), implementations must check
 * {@code LeaseFacade.isHeld()} before applying the command.
```

**Corrected:**
```java
 * <p>For state-changing commands (types 1–11, 12–13), implementations must check
 * {@code LeaseFacade.isHeld()} before applying the command.
 * Types 12 (BLOCK_TARGET) and 13 (UNBLOCK_TARGET) are session-layer state-changing
 * commands and must be fenced. Type 14 (QUERY_BLOCKED) is read-only and may be
 * served by any process regardless of lease state.
```

Or more concisely: change "types 1–11" → "types 1–13".

### Fix G-3: market-admin.md — AdminFIXTranslator fromUserRequestType() Javadoc

**Current:**
```java
 * Standard values: 4=KILL_SWITCH_SESSION.
 * Vendor values: 5=SUSPEND_PARTICIPANT, 6=UNSUSPEND_PARTICIPANT, 7=QUERY_SESSION_DETAIL.
```

**Corrected:**
```java
 * Standard values: 4=KILL_SWITCH_SESSION.
 * Vendor values: 5=SUSPEND_PARTICIPANT, 6=UNSUSPEND_PARTICIPANT, 7=QUERY_SESSION_DETAIL,
 *                8=UNBLOCK_SESSION, 9=UNBLOCK_FIRM, 10=UNBLOCK_ACCOUNT, 11=QUERY_BLOCKED.
```

### Fix G-4: market-admin.md — AdminRestController key methods

Add four methods after `killSwitchAccount`:

```java
@PostMapping("/kill-switch/session/{compId}/unblock")
ResponseEntity<?> unblockSession(@PathVariable String compId);

@PostMapping("/kill-switch/firm/{firmId}/unblock")
ResponseEntity<?> unblockFirm(@PathVariable String firmId);

@PostMapping("/kill-switch/account/{accountId}/unblock")
ResponseEntity<?> unblockAccount(@PathVariable String accountId);

@GetMapping("/kill-switch/blocked")
ResponseEntity<?> queryBlocked();
```

### Fix G-5: Feature 021 requirements Rule AD-9 — AdminCommand type enum

Add three rows after type 11 (`UNSUSPEND_PARTICIPANT`):

```
| 12 | `BLOCK_TARGET`   | Session (direct) |
| 13 | `UNBLOCK_TARGET` | Session (direct) |
| 14 | `QUERY_BLOCKED`  | Session (direct) |
```

These types fill the deliberate gap between 11 and 20. The range 15–19 remains
reserved (consistent with the existing gap between 11 and 20).

### Fix G-6: Feature 021 requirements Rule AD-7 — REST endpoints

Add to the state-changing table (after kill-switch/account):

```
| `POST` | `/admin/kill-switch/session/{compId}/unblock` | Unblock session | Session |
| `POST` | `/admin/kill-switch/firm/{firmId}/unblock`    | Unblock firm    | Session |
| `POST` | `/admin/kill-switch/account/{accountId}/unblock` | Unblock account | Session |
```

Add to the read-only table (after participants/{compId}):

```
| `GET` | `/admin/kill-switch/blocked` | List all blocked sessions, firms, accounts | Session |
```

### Fix G-7: Feature 021 requirements Rule AD-6 — FIX message mapping

Add four rows to the FIX message mapping table:

```
| Unblock session         | `UserRequest` (35=BE), `UserRequestType=8` (vendor: UnblockSession) | `UserResponse` (35=BF) |
| Unblock firm            | `UserRequest` (35=BE), `UserRequestType=9` (vendor: UnblockFirm)    | `UserResponse` (35=BF) |
| Unblock account         | `UserRequest` (35=BE), `UserRequestType=10` (vendor: UnblockAccount) | `UserResponse` (35=BF) |
| Query blocked targets   | `UserRequest` (35=BE), `UserRequestType=11` (vendor: QueryBlocked)   | `UserResponse` (35=BF) |
```

### Fix G-8: Feature 021 requirements Rule AD-15 — HA fencing scope

**Current:**
```
Each `AdminCommandHandler` checks the process's etcd lease (`LeaseFacade.isHeld()`)
before executing any state-changing command (types 1–11 per Rule AD-9).
...
Read-only commands (types 20–26) may be served by any process regardless of lease state.
```

**Corrected:**
```
Each `AdminCommandHandler` checks the process's etcd lease (`LeaseFacade.isHeld()`)
before executing any state-changing command (types 1–13 per Rule AD-9). Types 12
(BLOCK_TARGET) and 13 (UNBLOCK_TARGET) modify KillSwitchRegistry state in the
session layer and must be fenced identically to types 10–11.
...
Read-only commands (types 14, 20–26) may be served by any process regardless of lease state.
```

### Fix G-9: Feature 021 design.md — command router pseudocode

**Current:**
```
        // Session-layer commands → session
        case SUSPEND_PARTICIPANT, UNSUSPEND_PARTICIPANT:
            return sessionTransport
```

**Corrected:**
```
        // Session-layer commands → session
        case SUSPEND_PARTICIPANT, UNSUSPEND_PARTICIPANT,
             BLOCK_TARGET, UNBLOCK_TARGET, QUERY_BLOCKED:
            return sessionTransport
```

### Summary

| Gap | File | Change | Risk |
|-----|------|--------|------|
| G-1 | `market-admin.md` | Extend comment range 10–11 → 10–14 | Zero runtime impact; documentation |
| G-2 | `market-admin.md` | Extend HA fencing comment 1–11 → 1–13 | Zero runtime impact; documentation |
| G-3 | `market-admin.md` | Add vendor UserRequestType 8–11 to Javadoc | Zero runtime impact; documentation |
| G-4 | `market-admin.md` | Add 4 @PostMapping/@GetMapping method signatures | Zero runtime impact; documentation |
| G-5 | `feature 021 requirements.md` | Add types 12/13/14 to AD-9 enum table | None; propagates existing decision |
| G-6 | `feature 021 requirements.md` | Add 4 endpoint rows to AD-7 | None; propagates existing decision |
| G-7 | `feature 021 requirements.md` | Add 4 FIX rows to AD-6 | None; propagates existing decision |
| G-8 | `feature 021 requirements.md` | Update AD-15 fencing range to 1–13 | None; clarification only |
| G-9 | `feature 021 design.md` | Add BLOCK_TARGET/UNBLOCK_TARGET/QUERY_BLOCKED to router switch | None; pseudocode only |

---

## 6. Impact Assessment

All nine changes are propagation edits — the design decision already exists in
Feature 020's design.md and requires no new design work. The total size of all
changes is approximately 20 lines across three files. There are no structural
changes to any class, no new interfaces, and no schema changes.

The primary risk of **not** fixing this is silent kill switch failure at
implementation time: a developer implementing `AdminCommandRouter` from
`market-admin.md` alone (without reading Feature 020's design) would produce
a router that drops or misroutes `BLOCK_TARGET` commands, causing the kill
switch's blocking step to silently fail.

---

## 7. Summary

CM-34 has nine gaps across three files, all caused by a single propagation
failure: Feature 020's admin API extensions were not absorbed into Feature 021's
canonical tables or into `market-admin.md`.

The complete fix set:

1. `market-admin.md` (4 edits: G-1, G-2, G-3, G-4):
   - Extend `sessionTransport` comment to include types 12–14
   - Extend HA fencing Javadoc to include types 12–13
   - Add UserRequestType 8–11 to `AdminFIXTranslator` Javadoc
   - Add 4 missing endpoint methods to `AdminRestController`

2. `feature 021 requirements.md` (4 edits: G-5, G-6, G-7, G-8):
   - Add types 12/13/14 rows to Rule AD-9 type enum
   - Add 4 unblock/query-blocked endpoint rows to Rule AD-7
   - Add 4 FIX UserRequestType rows to Rule AD-6
   - Update Rule AD-15 fencing range from 1–11 to 1–13

3. `feature 021 design.md` (1 edit: G-9):
   - Add BLOCK_TARGET, UNBLOCK_TARGET, QUERY_BLOCKED cases to router pseudocode

All edits are low-risk and mechanical. They should be made together to keep the
four documents (Feature 020 design.md, Feature 021 requirements.md,
Feature 021 design.md, market-admin.md) fully consistent.
