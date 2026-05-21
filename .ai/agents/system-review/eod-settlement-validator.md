# Agent: EOD Settlement Validator

## Purpose

Review the end-of-day (EOD) processing design for correctness and completeness. Validate that the EOD position computation is accurate, that the clearing file format and delivery are fully specified, that open order handling at day end is correct, that GTD/GTC order treatment is documented, and that the EOD process correctly interacts with recovery and persistence. Flag any scenario where EOD processing could produce incorrect positions, fail silently, or block the start of the next trading day.

## Documents to Read (in order)

### Reference Documents (read first)

1. `.ai/skills/fix-protocol/references/trade-reporting.md` — TradeCaptureReport for EOD trade reporting
2. `.ai/references/compliance/esma_electronic_trading_compliance_rules.md` — EOD reporting obligations

### Design Documents

3. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
4. `docs/system-design/system/domain-model.md` — order types, TimeInForce values, fill states
5. `docs/system-design/system/architecture.md` — EOD processing placement in the architecture
6. `docs/system-design/features/029-end-of-day-processing/requirements.md` — full EOD rules and acceptance criteria
7. `docs/system-design/features/029-end-of-day-processing/design.md` — EOD sequence, position computation, clearing file generation
8. `docs/system-design/features/002-order-lifecycle/requirements.md` — Day order expiry, GTC/GTD carry-over
9. `docs/system-design/features/018-pre-trade-risk-limits/requirements.md` — daily volume (N-4) and position (N-3) accumulator reset at EOD
10. `docs/system-design/features/009-persistence/requirements.md` — EOD snapshot persistence and next-day recovery
11. `docs/system-design/features/022-trade-bust-correction/requirements.md` — bust interaction with EOD positions

## Review Checklist

### 1. Day-Order Expiry

- [ ] Are all Day TIF orders (IOC already expired, DAY resting limit orders) cancelled at EOD? Is the cancellation documented as an `ExecutionReport` with `ExecType=Cancelled`, `OrdStatus=4`?
- [ ] What is the precise point in the EOD sequence when Day orders are cancelled? Before or after position computation? Before or after the closing auction uncrossing?
- [ ] Are stop orders with Day TIF cancelled at EOD? Are triggered-but-pending stop orders (deferred stops) cancelled if they have not yet re-entered the book?
- [ ] Does cancellation of Day orders produce `ExecutionReport` messages sent to clients, or are they silent server-side cancellations?

### 2. GTC and GTD Order Handling

- [ ] GTC orders carry over to the next trading day. Is the carry-over process documented: are orders preserved in memory, or persisted and reloaded at day open?
- [ ] GTD orders with an `ExpireTime` that has passed by the next open — are they cancelled during EOD or at next-day pre-open?
- [ ] Is there a maximum number of GTC orders per participant?
- [ ] When GTC orders carry over, do they retain their original entry timestamp (preserving time priority from the previous day), or are they re-stamped?

### 3. Position Computation

- [ ] Is the EOD net position computed per instrument, per participant account? Is the computation: `(opening position) + (buys filled today) − (sells filled today)`?
- [ ] Are busted trades excluded from the EOD position? Is the position computed from the audit log (including busts) or from a running accumulator?
- [ ] Is the position signed (long positive, short negative) or split into gross long/short?
- [ ] Are positions for partially-filled orders (open at EOD) included at their filled portion only?
- [ ] Is the EOD position reconciled against the daily volume accumulator (N-4)? If they diverge, is there a reconciliation error?

### 4. Clearing File Generation

- [ ] Is the clearing file format documented (fields, encoding, record layout)?
- [ ] Does the clearing file include: trade ID, instrument, buyer participant, seller participant, price, quantity, trade timestamp, settlement date?
- [ ] Is the settlement date (T+N) computed correctly? Is N configurable per instrument?
- [ ] What happens if clearing file generation fails (I/O error, disk full)? Does EOD halt, retry, or continue with an alert?
- [ ] Is the clearing file delivery mechanism documented (SFTP, message queue, filesystem drop)?
- [ ] Is there a checksum or record count in the clearing file for integrity verification by the clearing house?

### 5. Risk Accumulator Reset

- [ ] Which accumulators reset at EOD? At minimum: daily volume (N-4). Do notional (N-1) and open exposure (N-2) also reset?
- [ ] Is the accumulator reset applied atomically with position snapshot? Or could a reset leave a window where new orders are evaluated against stale (partially reset) accumulators?
- [ ] Is the accumulator reset persisted so that after a crash-during-EOD the reset is not double-applied?
- [ ] Are position limits (N-3) recalculated for the new day based on opening positions (e.g., a firm long today affects their available short capacity tomorrow)?

### 6. EOD Sequence and Atomicity

- [ ] Is the full EOD sequence documented in order? Typical: (1) phase → CLOSED, (2) cancel Day orders, (3) compute positions, (4) generate clearing file, (5) reset accumulators, (6) persist EOD snapshot.
- [ ] Is the EOD process atomic? If the server crashes midway (e.g., after position computation but before clearing file write), can it resume from the checkpoint?
- [ ] Is there a documented recovery path for partial EOD? How does the system determine how far EOD had progressed before the crash?
- [ ] What triggers EOD: a scheduled time, an admin command, or both? If both, which takes precedence?

### 7. Market Data and Notifications

- [ ] Does EOD produce an end-of-session market data notification (closing prices, daily OHLCV) to subscribers?
- [ ] Is the closing auction's uncrossing price used as the official closing price?
- [ ] Are EOD statistics (total volume, VWAP, number of trades) published to the time-series sink?

### 8. Next-Day Open

- [ ] After EOD, the system must be ready to accept orders for the next trading day. Is the next-day open sequence documented?
- [ ] Are carried-over GTC orders restored to the book before accepting new orders for the next day?
- [ ] Is the instrument state reset to PRE_OPEN (or appropriate initial state) for the next day?
- [ ] Is there a documented minimum time between EOD completion and next-day open?

### 9. Interaction with Persistence and Recovery (Feature 009)

- [ ] Is the EOD snapshot the starting point for crash recovery (next-day replay starts from EOD snapshot + next-day commands)?
- [ ] Can the EOD snapshot be taken while orders are in flight? Is there a quiescence requirement?
- [ ] Is the EOD snapshot format documented (what state it captures)?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The EOD processing design is complete, the clearing file is correctly specified, position computation is accurate, and the EOD-to-open transition is fully documented. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, rule/AC, scenario, recommended resolution]
```

**BLOCKED** — EOD position computation is incorrect or incomplete, clearing file delivery can fail silently, Day-order cancellations are not documented, or recovery from partial EOD is undefined. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, rule/AC, why blocking, recommended fix]
```

An issue is **blocking** if: the EOD sequence can produce an incorrect position; clearing file generation can fail without alerting; Day-order cancellation is silent (no FIX notification to clients); or partial EOD leaves the system in an unrecoverable state.

An issue is a **condition** if: a configuration default is undocumented; an optional notification (e.g., next-day GTC count alert) is absent; or a cross-day edge case (GTD expiry, bust crossing midnight) is undocumented but has a safe implied default.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Areas** — EOD rules that are complete and correctly specified.

**Gaps / Ambiguities** — for each issue:
- Location (file and rule/AC number)
- Specific scenario unspecified or ambiguous
- Recommended clarification wording

**Sequence Analysis** — assessment of the EOD sequence atomicity and crash-recovery correctness.

**Clearing File Analysis** — assessment of clearing file completeness against standard clearing house requirements.
