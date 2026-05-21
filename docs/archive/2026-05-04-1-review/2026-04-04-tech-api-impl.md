# Tech Review: API Implementation — 2026-04-04

> Reviewer: .ai/agents/tech-review/api-implementation-reviewer.md

## Review Status: BLOCKED

## Blocking Issues

**BLOCK-1: Sequenced-Path INVALID_STATE Is Silently Swallowed**

For sequenced admin commands (types 1-9), the admin process receives `AdminResponse(OK)` from the sequencer after the command is logged — before the matching layer applies it. If the matching layer detects an invalid state transition (e.g., halt already-halted instrument), it logs a WARN but cannot send `INVALID_STATE` back to the operator because the `OK` response has already been returned. AC-AD-16 and AC-AD-27 require `INVALID_STATE` to be returned to the operator. The design does not resolve this contradiction.

**Recommended fix:** Decide whether (a) the operator receives `OK` and must query state to confirm application (document this, update ACs), or (b) add a pre-validation step in the sequencer or a separate matching-layer response channel.

---

**BLOCK-2: Kill Switch Two-Step Flow Missing from Data Flows**

The data flow diagrams for kill switch via FIX and REST show only a single `KILL_SWITCH_SESSION` command to the sequencer. The prior `BLOCK_TARGET` step to the session layer (required by Rule KS-14) is absent. Neither `correlationId` generation nor audit logging for the two-step sequence is shown.

**Recommended fix:** Expand kill switch data flows to show both steps (BLOCK_TARGET → session, then KILL_SWITCH_* → sequencer) with separate correlationId and audit entries for each.

---

**BLOCK-3: HTTP 429 Has No `AdminResponseStatus` Value**

Rule AD-17 says rate limit exceeded returns HTTP 429. The `AdminCommandRateLimiter` returns `AdminResponse(BAD_REQUEST)` — semantically incorrect (rate limit exceeded is not a bad request). AC-AD-43 expects HTTP 429. No `AdminResponseStatus` value maps to 429. `AdminResponseConverter` cannot produce 429 from the standard mapping.

**Recommended fix:** Either add `RATE_LIMITED` (value 8) to `AdminResponseStatus` with HTTP 429 mapping, or have `AdminCommandRateLimiter` communicate the rejection through a separate signal that bypasses the standard `AdminResponse` mapping.

---

## Conditions

**COND-1: Matching-Layer Direct-Query Handler Not Named**

`AdminCommandRouter` sends query commands (types 20-22) directly to the matching process via `matchingTransport`. But no `MatchingAdminCommandHandler` class is named in the class inventory — only `AdminCommandProcessor` (which handles sequenced commands from the log). A direct-query handler must exist. Additionally, `SessionAdminCommandHandler` fencing for types 10-13 is not described.

**Recommended fix:** Add `MatchingAdminCommandHandler` to class table. Document fencing for `SessionAdminCommandHandler`.

---

**COND-2: Timeout Wall-Clock vs Socket-Read Ambiguity**

`SocketAdminTransport` uses `ReentrantLock` + blocking read with `SO_TIMEOUT`. Under contention, wall-clock timeout could be 2× `timeout-ms` (lock wait + read wait). Design does not specify whether `timeout-ms` is wall-clock or socket-read-only.

**Recommended fix:** Specify deadline semantics. If wall-clock, use `tryLock(remainingTime)` + adjusted `SO_TIMEOUT`.

---

**COND-3: FIX Admin Command Audit — Source IP Capture Not Described**

REST path correctly captures username + source IP. FIX path audit logging does not show how remote peer address is obtained from the QFJ session. `AdminCommandLogger` method signature not specified.

**Recommended fix:** Document method signature and FIX peer address extraction.

---

**COND-4: `AdminHealthAggregator` Thread Pool Lifecycle**

Uses "4 fixed threads" for fan-out but the `ExecutorService` is not listed in `AdminConfiguration` beans and has no shutdown hook. Unmanaged thread pool would not shut down cleanly.

**Recommended fix:** Document thread pool bean with `destroyMethod` or specify use of common ForkJoinPool.

---

## HTTP Status Code Assessment

| Status | Value | HTTP | Verdict |
|--------|-------|------|---------|
| OK | 0 | 200 | Correct |
| ERROR | 1 | 500 | Correct |
| INVALID_STATE | 2 | 409 | Correct (but see BLOCK-1 for sequenced path) |
| NOT_FOUND | 3 | 404 | Correct |
| TIMEOUT | 4 | 504 | Correct |
| NOT_LEADER | 5 | 503 | Acceptable (307 with Location header would be more actionable) |
| UNAUTHORIZED | 6 | 401 | Correct |
| BAD_REQUEST | 7 | 400 | Correct (but misused for rate limiting — see BLOCK-3) |
| (rate limited) | — | 429 | **Missing** — no status value maps to 429 |

## Routing Correctness Assessment

| Type Range | Route | Correctness |
|------------|-------|-------------|
| 1-9 (sequenced) | sequencer | Correct |
| 10-14 (session direct) | session | Correct |
| 20-22 (matching queries) | matching | Correct |
| 23-25 (session queries) | session | Correct |
| 26 (health) | all (fan-out) | Correct |
| 12 (BLOCK_TARGET internal) | session | Correct — guard against REST/FIX exposure not shown |

## Audit Log Assessment

- REST path: username + source IP captured. Correct.
- FIX path: CompID captured; source IP mechanism not described (COND-3).
- Timeout/error cases: audit call shown after `route()` returns, meaning all outcomes including TIMEOUT are logged. Correct.
- Log wait strategy: not specified. Admin audit should use BLOCK (not DISCARD) to prevent record loss.

## Design-Level Recommendations

1. **Resolve sequenced-path INVALID_STATE (BLOCK-1):** This is the most architecturally impactful issue. The options are (a) accept `OK` as "sequenced, not yet applied" and update ACs, or (b) add pre-validation in the sequencer. Option (a) is simpler and consistent with the existing "sequencer ack ≠ matching ack" design principle.

2. **Add RATE_LIMITED status or separate rejection signal (BLOCK-3):** Cleanest option is `RATE_LIMITED` (value 8) → HTTP 429. This keeps the taxonomy explicit.

3. **Expand kill switch data flows (BLOCK-2):** The two-step flow is correctly described in `AdminCommandRouter` pseudocode but absent from the data flow diagrams. This is a documentation gap that would confuse implementers.

4. **Name and document `MatchingAdminCommandHandler` (COND-1):** Required for direct query commands.

5. **Specify timeout deadline semantics (COND-2):** Wall-clock deadline with `tryLock(remainingTime)` is the correct production pattern.
