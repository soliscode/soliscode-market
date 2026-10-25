# Agent: API Implementation Reviewer

## Purpose

Verify that the tech design for an API feature correctly implements the system-level API specification. This reviewer focuses on four implementation-specific concerns: HTTP status code correctness, request and response validation, internal transport wire format completeness, and handler thread safety. It also checks HA fencing, timeout implementation, and audit log integration.

This reviewer is general-purpose and can be applied to any feature that exposes an API surface. Apply it to each API feature separately:

- **Feature 021 (Admin API)** — the primary gap; covers `AdminRestController`, `AdminFIXHandler`, `AdminTransport` (SBE), `AdminCommandRouter`, and `AdminCommandHandler` implementations
- **Feature 017 (Drop Copy)** — if a dedicated review of the `TradeCaptureReport` delivery implementation is needed

> **Scope boundary:** SBE schema correctness against wire format field tables is covered by `serialization-reviewer.md`. Spring bean wiring and `@ConditionalOnProperty` topology selection is covered by `wiring-reviewer.md`. Authentication implementation (bcrypt, TLS) is covered by `security-validator.md`. This reviewer focuses on API implementation correctness that is not covered by those three reviewers.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to trace callers across module boundaries, `mcp__jdtls__definition` to navigate to handler/router implementations, `mcp__jdtls__diagnostics` to confirm the reviewed code compiles
- `.ai/skills/static-analysis/static-analysis.md` — flag missing JSpecify nullness annotations on public API, unreviewed `@SuppressWarnings("NullAway")`, and open ErrorProne/NullAway findings in reviewed code

## Documents to Read

Adapt this list to the feature under review. For **Feature 021 (Admin API)**:

1. `docs/tech-design/features/021-operator-admin-api.md` — class designs, SBE wire format, `SocketAdminTransport`, `AdminCommandRouter`, `AdminRestController`, `AdminFIXHandler`, `AdminCommandProcessor`
2. `docs/system-design/features/021-operator-admin-api/requirements.md` — REST endpoints (Rule AD-7), error response format, acceptance criteria, edge cases
3. `docs/system-design/features/021-operator-admin-api/design.md` — design decisions
4. `docs/tech-design/reference/framework-patterns.md` — Spring MVC REST patterns, exception handling, `@RestControllerAdvice`
5. `docs/tech-design/reference/java-conventions.md` — `AdminCommand`, `AdminResponse`, `AdminCommandType` class descriptions
6. `docs/tech-design/reference/build-and-test.md` — module graph; `market-admin` module placement

---

## Review Checklist

### 1. HTTP Status Code Correctness

The `AdminRestController` maps `AdminResponse` status codes to HTTP responses. Verify that the mapping in the tech design is correct against REST conventions:

- [ ] **`OK` (0) → HTTP 200:** correct for read-only queries and synchronous state-changing operations that have already been applied.
- [ ] **`INVALID_STATE` (2) → HTTP 409 Conflict:** correct — the request was valid but the target is in a conflicting state.
- [ ] **`NOT_FOUND` (3) → HTTP 404:** correct.
- [ ] **`TIMEOUT` (4) → HTTP 504 Gateway Timeout:** correct — the admin process is acting as a gateway to the target process.
- [ ] **`NOT_LEADER` (5) → HTTP 503 Service Unavailable:** acceptable, but HTTP 307 Temporary Redirect (to the leader's address) would be more actionable for REST clients. Is the `NOT_LEADER` response accompanied by a `Location` header or a body field indicating the leader's address, or must the operator find the leader manually?
- [ ] **`ERROR` (1) → HTTP 500:** correct for unexpected internal failures. Is there a risk of 500 being returned for what should be a 400 (bad request, e.g., invalid `symbol` path parameter that cannot be resolved to an `instrumentId`)? Is parameter validation done before the command is dispatched?
- [ ] **Missing HTTP 400:** Is there any path through `AdminRestController` that should return HTTP 400 (malformed request, unknown path parameter) but instead returns HTTP 500 or passes an invalid `AdminCommand` to the transport?
- [ ] **Missing HTTP 202 Accepted:** State-changing commands routed through the sequencer return an `AdminResponse` after sequencing but before the matching layer applies the command. Should the HTTP response be 202 Accepted (the command has been queued, not yet applied) rather than 200 OK? The current design returns 200 with the assigned sequence number — is this documented as an intentional choice?

### 2. Request Validation

`AdminRestController` receives HTTP requests with path parameters (`{symbol}`, `{compId}`, `{firmId}`, `{accountId}`) that must be resolved to internal integer identifiers:

- [ ] Does `AdminRestController` validate that `{symbol}` resolves to a known `instrumentId` before constructing an `AdminCommand`? If the symbol is unknown, is HTTP 404 returned immediately (without dispatching to the transport) or is the invalid `instrumentId=0` forwarded?
- [ ] Does `AdminRestController` validate that `{compId}` resolves to a known session before dispatching KILL_SWITCH_SESSION / SUSPEND_PARTICIPANT commands? Or does it dispatch with `sessionId=0` and rely on the target process to return `NOT_FOUND`?
- [ ] Is there a documented `InstrumentRegistry` class in `market-admin` that caches `symbol → instrumentId` mappings? How is this cache populated at startup and kept current if instruments are added while the admin process is running?
- [ ] Are path parameters sanitised for injection risk? Path parameters are used directly as identifiers — are they length-bounded and character-restricted (alphanumeric + dash only) before being included in log entries?

### 3. Response Schema Completeness

The REST response format defines two shapes: success body (`status`, `command`, `instrument`, `sequenceNumber`, `timestamp`) and error body (`status`, `code`, `message`). Verify these are complete:

- [ ] For read-only query responses (`GET /admin/instruments/{symbol}/state`, `GET /admin/sessions/{compId}`, etc.), the success body shape is different from the state-changing command success body — it carries query result data, not a `sequenceNumber`. Is a separate response class (`AdminQueryResponse` or equivalent) defined for query results, or is the state-changing success body reused with empty fields?
- [ ] The `AdminResponse.payload` field is `byte[]` (JSON-encoded). Is there a documented schema for each query command's payload? For example, what JSON fields does `QUERY_SESSION_DETAIL` return? If the payload schema is undocumented, operators cannot parse the response without reading source code.
- [ ] Is the `timestamp` in the success body wall-clock time (ISO 8601) or the sequencer's sequence number timestamp? For commands routed through the sequencer, the sequence number is returned — is a wall-clock timestamp also included?
- [ ] For the FIX interface, does `AdminFIXHandler` produce the same diagnostic information in its response messages as `AdminRestController` does in its JSON responses? Or are FIX responses more terse (just a status code with no descriptive message)?

### 4. `SocketAdminTransport` Thread Safety

The tech design states that `SocketAdminTransport` uses a `ReentrantLock` on the socket write/read. Verify this is sufficient:

- [ ] `SocketAdminTransport.send(AdminCommand command)` encodes the command, sends it, and blocks for the response within a single lock acquisition. Is the lock held for the entire round-trip (send + blocking receive)? If yes, all concurrent callers serialize — no two commands can be in-flight simultaneously. Is this the intended behaviour, or can multiple commands be pipelined?
- [ ] If the lock is held for the full round-trip and `timeout-ms` is 5000 ms default, then at high admin command rate, the effective admin throughput is limited to `1000 / timeout_ms` commands per second in the worst case (when every command times out). Is this limit acceptable?
- [ ] What happens if `SocketAdminTransport` holds the lock and the target process disconnects mid-receive? Does the socket read throw, release the lock (via `finally`), and return a `TIMEOUT` response? Or can the lock be leaked on unexpected disconnection?
- [ ] `SocketAdminTransport` reconnects on connection loss. Does reconnection happen inside the lock (blocking all concurrent callers during reconnect) or outside (failing the current call with `TIMEOUT` and reconnecting in the background)? The reconnect strategy directly affects admin availability during target process restarts.

### 5. HA Fencing in `AdminCommandHandler`

Rule AD-15 requires each `AdminCommandHandler` to check `LeaseFacade.isHeld()` before executing state-changing commands:

- [ ] Does `AdminCommandProcessor` (matching layer) call `LeaseFacade.isHeld()` before applying types 1–9 (instrument state changes, kill switch)? Is this check performed on the matching thread, and does it involve any I/O (etcd round-trip) that could add latency to the hot path?
- [ ] Does `SessionAdminCommandHandler` call `LeaseFacade.isHeld()` before applying types 10–13 (participant suspend/unsuspend, block/unblock)?
- [ ] Is the lease check a local cached value (last-known lease state, refreshed asynchronously) or a synchronous etcd call per command? A synchronous etcd call per admin command adds a network round-trip on the admin processing path — is this latency acceptable?
- [ ] What is the TOCTOU window between `isHeld()` returning `true` and the command being applied? Could the lease expire between the check and the application? Is this race documented as an accepted risk (consistent with the fencing-on-write invariant for sequencer writes)?
- [ ] For read-only queries (types 14, 20–26), fencing is explicitly not required. Is there a check in `AdminCommandHandler` that skips fencing for query types, or is fencing bypassed by type-checking before dispatch?

### 6. Timeout Implementation

Admin commands block for up to `market.admin.transport.timeout-ms`. Verify the timeout is correctly implemented:

- [ ] Does `SocketAdminTransport` use a socket `SO_TIMEOUT` (read timeout) set to `timeoutMs` to bound the blocking `receive`? Or is the timeout implemented via a separate `ScheduledExecutorService` that cancels the blocking call?
- [ ] If `SO_TIMEOUT` is used, does a `SocketTimeoutException` propagate correctly as an `AdminResponse` with `status=TIMEOUT` rather than as an uncaught exception that crashes the admin process?
- [ ] Is the `correlationId` used to match responses to requests? If a timed-out response arrives late (after the timeout), is it discarded based on the stale `correlationId`, or does it corrupt the next pending response?
- [ ] Does `InProcessAdminTransport.send()` apply any timeout? In Topology A, the handler is called synchronously on the calling thread — an infinite loop in a handler would hang the admin thread with no timeout escape. Is this accepted for Topology A (development-only)?

### 7. `AdminCommandRouter` Routing Correctness

`AdminCommandRouter` inspects `AdminCommandType.isSequenced()` and `isStateMutating()` to determine the routing path:

- [ ] Does `AdminCommandType.isSequenced()` return `true` for exactly types 1–9 (instrument state changes and kill switch) and `false` for all others? Verify the type boundary is correct — type 10 (`SUSPEND_PARTICIPANT`) is state-mutating but goes to the session layer directly, not through the sequencer.
- [ ] Does `AdminCommandRouter` correctly differentiate between sequencer-routed commands (types 1–9) and session-direct commands (types 10–13)? If a type is misclassified, it would be silently no-oped or processed out of order.
- [ ] For `QUERY_SYSTEM_HEALTH` (type 26), which routes to "All" processes: does `AdminCommandRouter` fan out to all target processes, collect all responses, and aggregate them? Is the aggregation logic in `AdminHealthAggregator` described? What happens if one target process is unreachable — does the health query return partial results or a failure?
- [ ] Is there a catch-all for unrecognised `commandType` values in `AdminCommandRouter`? If a future command type is added to the enum but `AdminCommandRouter` is not updated, is the unhandled type silently dropped or does it return an error?

### 8. Structured Audit Log Integration

Rule AD-14 requires every admin command to be logged. The tech design lists `AdminCommandLogger` in `market-admin`:

- [ ] Does `AdminCommandLogger` log both the inbound command and the outbound response as a single correlated log entry (or two entries linked by `correlationId`)? A single log entry with both command and response fields is easier to query than two separate entries.
- [ ] Is `AdminCommandLogger` called for all command outcomes, including `TIMEOUT` and `NOT_LEADER`? A timeout that is not logged leaves an audit gap.
- [ ] For FIX admin commands, does `AdminFIXHandler` pass the FIX `SenderCompID` to `AdminCommandLogger` as the operator identity? For REST commands, does `AdminRestController` pass the authenticated username (from Basic Auth) and source IP?
- [ ] Is there a risk of `AdminCommandLogger` blocking the admin thread? If the async log appender's ring buffer is full, `AdminCommandLogger` would block on the session thread's `BLOCK` wait strategy. Is the admin thread's logging wait strategy also `BLOCK`, or `DISCARD`? Admin audit records should not be discarded — `BLOCK` is the correct strategy here.

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — HTTP status codes are correct, request validation prevents invalid commands reaching the transport, response schemas are complete, `SocketAdminTransport` is thread-safe, HA fencing is correctly implemented, timeouts are bounded and handled, routing is correct, and audit log captures all outcomes.

**APPROVED WITH CONDITIONS** — Implementation gaps exist but do not produce incorrect behaviour in normal operation. Immediately follow with:

```
## Conditions
1. [Class/endpoint/section, issue, recommended fix]
```

**BLOCKED** — A gap that would produce silent data corruption, incorrect state, or leave the admin process unresponsive. Immediately follow with:

```
## Blocking Issues
1. [Class/endpoint/section, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a lock can be leaked on socket disconnection (admin process deadlocks); a fencing check is absent (passive standby applies a state-changing command); an unknown `commandType` is silently dropped with no error response; or audit log records can be silently discarded.

An issue is a **condition** if: an HTTP status code is sub-optimal but not incorrect (e.g., 200 vs 202); a query payload schema is undocumented but the endpoint functions; or `InProcessAdminTransport` has no timeout for Topology A (development-only).

### Detail Sections

**HTTP Status Code Assessment** — mapping table with correctness verdict per code; missing codes flagged.

**Validation Assessment** — path parameter resolution, invalid input handling, HTTP 400 coverage.

**Response Schema Assessment** — query response payloads documented vs undocumented; FIX vs REST parity.

**Transport Thread Safety Assessment** — lock scope, reconnect strategy, correlationId handling.

**HA Fencing Assessment** — fencing implementation per handler; lease check latency; TOCTOU window.

**Routing Correctness Assessment** — type classification, fan-out for health queries, catch-all handling.

**Audit Log Assessment** — completeness, operator identity capture, wait strategy correctness.

**Design-Level Recommendations** — additions to the tech design that would close identified gaps.
