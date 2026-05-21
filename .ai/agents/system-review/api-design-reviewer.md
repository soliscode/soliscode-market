# Agent: API Design Reviewer

## Purpose

Review any API feature's system-level design for command/endpoint completeness, idempotency specification, error taxonomy, concurrency semantics, cross-interface consistency, state machine alignment, and audit trail coverage. This reviewer operates on the language-agnostic requirements and design documents — it does not evaluate implementation technology, HTTP status codes, wire format encoding, or framework wiring (those are the tech-phase API reviewer's responsibility).

This reviewer is general-purpose and can be applied to any feature that exposes an API surface. Apply it to each API feature separately:

- **Feature 021 (Admin API)** — the primary gap; covers the REST and FIX admin interfaces together
- **Feature 017 (Drop Copy)** — if a dedicated review of the `TradeCaptureReport` API design is needed

> **Scope boundary:** FIX protocol correctness (tag numbers, enumeration values, session-layer sequencing) is covered by `fix-standard-validator.md`. Security authentication and authorisation implementation is covered by `security-validator.md`. This reviewer focuses on API design principles, not protocol compliance.

## Documents to Read

Adapt this list to the feature under review. For **Feature 021 (Admin API)**:

1. `docs/system-design/features/021-operator-admin-api/requirements.md` — command set (Rule AD-9), REST endpoints (Rule AD-7), FIX message mapping (Rule AD-6), state transition table (Rule AD-13), error responses, edge cases
2. `docs/system-design/features/021-operator-admin-api/design.md` — design decisions and derivation notes
3. `docs/system-design/features/016-market-phases-auctions/requirements.md` — state machine the admin API must align with (Rule AD-13 references it)
4. `docs/system-design/features/020-kill-switch/requirements.md` — kill switch commands routed through admin API
5. `docs/system-design/system/constitution.md` — in-scope operations, NFRs, anti-patterns
6. `docs/system-design/system/architecture.md` — admin transport, topology notes (§3.5 admin flow), config schema for admin keys

---

## Review Checklist

### 1. Command and Endpoint Set Completeness

The API must expose every operation that an operator is expected to perform. Cross-reference the command enum / REST endpoint table against all documented domain operations:

- [ ] For every state-changing operation in the domain requirements (halt, resume, suspend, unsuspend, trigger auction, kill switch, participant suspend/unsuspend), is there a corresponding API command and REST endpoint?
- [ ] For every read-only query an operator would reasonably need (instrument state, session state, system health, blocked targets), is there a corresponding API endpoint?
- [ ] Are there any gaps between the FIX command set and the REST endpoint set? Every operation available via FIX admin should also be available via REST (or explicitly documented as FIX-only with rationale). Operators using REST must not be unable to perform operations that FIX operators can.
- [ ] Is there an operation in the command type enum that has no corresponding REST endpoint (i.e., a command that can only be triggered via FIX or programmatically, with no REST surface)? If so, is this intentional and documented?
- [ ] Does the command type enum include a `BLOCK_TARGET` type (distinct from `KILL_SWITCH_*`)? If kill switch both cancels orders (via sequencer) and blocks the target (in the session layer), is this two-step flow documented? Can an operator block a target without triggering a kill switch?

### 2. Idempotency Specification

For each state-changing operation, the idempotency contract must be explicit:

- [ ] Is the idempotency of each command documented? The edge cases section of Feature 021 states that halt-when-already-halted returns `INVALID_STATE` (non-idempotent). Is this the correct choice for all commands, and is the rationale stated?
- [ ] For kill switch commands (cancel all orders for session/firm/account): if the session has no open orders, does the command succeed silently (`OK`) or return an error? Is this documented? Idempotent kill-switch behaviour (re-triggering when already blocked) should be explicit.
- [ ] For unblock commands: what is the response if the target is not currently blocked? `OK` (idempotent) or `NOT_FOUND`? This is not documented in the edge cases.
- [ ] For participant suspend/unsuspend: what is the response if the participant is already in the requested state? `INVALID_STATE` (consistent with instrument halt) or `OK` (idempotent)?
- [ ] Is there a general idempotency rule documented (e.g., "all state-changing commands that encounter the target already in the requested state return `INVALID_STATE`"), or is it decided per-command? Inconsistency would confuse operators writing automation scripts.

### 3. Error Taxonomy

The error response set (`OK`, `ERROR`, `INVALID_STATE`, `NOT_FOUND`, `TIMEOUT`, `NOT_LEADER`) must cover all documented failure modes:

- [ ] Is every failure mode in the edge cases section represented by a specific error code? Map each edge case to a code:
  - "Halt when already HALTED" → `INVALID_STATE` ✓
  - "Kill switch for unknown session" → `NOT_FOUND` ✓
  - "Admin command while sequencer unavailable" → `TIMEOUT` ✓
  - "Command sent to passive standby" → `NOT_LEADER` ✓
  - "Halt during active auction uncrossing" → `INVALID_STATE` ✓
  - Are there any edge cases without a mapped error code?
- [ ] Is there a distinction between `ERROR` (unexpected internal failure) and `INVALID_STATE` (the operation is semantically invalid right now)? If both exist, is it clear when each is used? `ERROR` should never be used for an expected business condition.
- [ ] Is the error response body format consistent between the FIX and REST interfaces? The REST response includes a `code` string and `message` string. Does the FIX `AdminResponse` carry an equivalent code and message? If not, FIX operators receive less diagnostic information than REST operators.
- [ ] Is there a documented error code for authorisation failures (command issued by an operator without the required role or from an unauthorised CompID)? The current error taxonomy has no `UNAUTHORIZED` or `FORBIDDEN` code.
- [ ] Is there an error code for malformed requests (missing required field, invalid enum value)? The current taxonomy has no `BAD_REQUEST` equivalent.

### 4. Concurrency Semantics

Multiple operators or automated systems may issue commands simultaneously. The concurrency behaviour must be documented:

- [ ] What happens when two concurrent commands target the same instrument (e.g., REST halt and FIX halt at the same time)? The edge cases state: "Both are sequenced; first-to-arrive is applied; second may see `INVALID_STATE`." Is this the correct semantic? Is the first-sequenced guarantee sufficient for operator expectations?
- [ ] What happens when a kill switch command and a new `NewOrderSingle` from a FIX client arrive at the sequencer simultaneously? Does the sequencer guarantee ordering? Is it possible for an order to slip through after the kill switch is sequenced but before the matching layer applies it?
- [ ] What happens if an operator issues a kill switch and an unblock for the same session in rapid succession? Are these operations ordered by the sequencer (kill switch is sequenced; unblock goes to session layer directly) — meaning the unblock could arrive at the session layer before the kill switch clears the order book? Is this race documented?
- [ ] Is the `correlationId` space managed to prevent collisions when multiple operators issue concurrent commands? If two admin clients generate `correlationId` independently, can they collide? Is there a documented ID allocation scheme?

### 5. Cross-Interface Consistency

Both a FIX admin client and a REST client must see the same API semantics:

- [ ] Is every state-changing operation in the REST endpoint table present in the FIX message mapping table (Rule AD-6)? Produce a side-by-side mapping and flag any asymmetries.
- [ ] Are the error semantics equivalent across interfaces? If REST returns HTTP 409 for `INVALID_STATE` and FIX returns an `AdminResponse` with `status=INVALID_STATE`, do both include the same descriptive reason?
- [ ] For query endpoints: does the REST `GET /admin/instruments/{symbol}/state` return the same data as a FIX `SecurityStatusRequest` snapshot query? Are the response fields consistent?
- [ ] Does the FIX interface support all unblock operations (session, firm, account unblock), or are some operations REST-only? The FIX message mapping in Rule AD-6 lists `UnblockSession`, `UnblockFirm`, `UnblockAccount` — verify these are all present.

### 6. State Machine Alignment

Admin commands that change instrument or participant state must align with the documented state machines:

- [ ] Is every valid admin state transition listed in Rule AD-13 also present in Feature 016's state machine (market phases)? Cross-check each row of the AD-13 table against the Feature 016 phase transition diagram.
- [ ] Are there transitions in Feature 016's state machine that are not exposed via the admin API (i.e., transitions that can only happen via the trading schedule, not via operator action)? This is not an error, but it should be explicit — the admin API documents what operators can do; the trading scheduler does the rest.
- [ ] Is `TRIGGER_INTRADAY_AUCTION` from `CONTINUOUS` state documented in Rule AD-13? (The feature spec mentions it — verify it is in the transition table.)
- [ ] For participant suspension: is there a documented participant state machine that mirrors the instrument state machine? Or is participant suspended/unsuspended a simple boolean toggle with no state machine?

### 7. Rate Limiting on Admin Commands

- [ ] Is there a rate limit on admin command submission? Unrestricted admin command throughput could allow a runaway automation script to flood the sequencer with `AdminCommand` frames.
- [ ] If there is no rate limit, is this explicitly a design decision with rationale (e.g., "admin interface is not on the hot path; operator commands are infrequent; network-level ACLs prevent abuse")?
- [ ] Is the admin transport's `timeout-ms` the only protection against a hung command holding up the admin process thread? If `AdminCommandRouter` sends a command and blocks for up to `timeout-ms`, can a slow target process block all subsequent admin commands during that window?

### 8. Audit Trail Coverage

- [ ] Rule AD-14 requires every admin command to be logged with timestamp, operator identity, command type, parameters, response status, and sequence number. Does the structured log event format cover all these fields?
- [ ] Is the operator identity captured for both interfaces: FIX CompID for FIX admin commands, REST source IP + username for REST commands?
- [ ] Are read-only queries (GETs) also audited? Rule AD-14 states "both state-changing and read-only." Is the rationale for auditing reads documented (regulatory surveillance requirement vs. general operational logging)?
- [ ] Where are admin audit logs stored relative to trade audit logs (Feature 028)? Are they in the same file or separate files? The design states they are separate — is this the correct operational decision?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The API is complete against domain requirements, idempotency is specified for all state-changing operations, the error taxonomy covers all documented failure modes, concurrency semantics are documented, both interfaces are consistent, and rate limiting and audit trail are addressed.

**APPROVED WITH CONDITIONS** — Gaps exist but do not create operator confusion or silent failure modes in normal use. Immediately follow with:

```
## Conditions
1. [Rule/endpoint/section, issue, recommended fix]
```

**BLOCKED** — A gap that would leave an operator unable to perform a required operation, would produce undefined behaviour on concurrent commands, or has an incomplete error taxonomy that leaves operators unable to diagnose failures. Immediately follow with:

```
## Blocking Issues
1. [Rule/endpoint/section, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a required operation has no API surface; an error condition produces no specific code (operator cannot distinguish failure modes); or concurrent commands can produce silent data corruption or incorrect state.

An issue is a **condition** if: an idempotency decision is undocumented but the behaviour is otherwise deterministic; a query is missing from one interface but present in the other; or rate limiting is absent but the threat model is low-risk.

### Detail Sections

**Completeness Matrix** — side-by-side table of domain operations vs. REST endpoints vs. FIX commands; gaps highlighted.

**Idempotency Table** — per-command idempotency contract; undocumented cases flagged.

**Error Coverage Matrix** — edge cases mapped to error codes; any unmapped failure modes.

**Concurrency Assessment** — identified race conditions or undefined concurrent behaviours.

**Interface Consistency Assessment** — REST vs FIX symmetry; asymmetries with rationale or flag.

**Design-Level Recommendations** — additions to `requirements.md` or `design.md` that would close identified gaps.
