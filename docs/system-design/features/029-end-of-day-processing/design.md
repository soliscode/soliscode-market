# Feature 029 — End-of-Day Processing: Design

> See [requirements.md](requirements.md) for rules and acceptance criteria.
>
> **As implemented (T-0599, ADR 062).** Settlement saves nothing but its files: there is no watermark and no floor. Each source's dates are found from its own day-end records (a shard's `DAY_CLOSED` that closed, an RFQ marker), so a run interrupted and started again, a restart or a takeover reads the same events. On a matching cluster settlement has one source for each shard, read from a member's recording of the shard's output from its first record, each fill carrying the account, instrument and side the engine wrote into it. The watermark steps in the diagrams and decisions below are the original design, not what is built.
>
> **As implemented (T-0523, ADR 061).** `EOD_CUT` and the run's venue-wide `CANCEL_ALL_DAY` are replaced by one venue command, `CLOSE_DAY(D)`, sent to every matching shard; each shard keeps the last date it closed in its state and snapshot, cancels its Day orders and closes every date up to `D` it had not closed in one `DAY_CLOSED` record, or answers already. No process saves a business date: `EndOfDayLedger`, `end-of-day.last` and `market.eod.state-dir` are gone, the run learns each shard's date from its records, and settlement settles each date that every shard has closed and that has no file in `market.eod.output-dir`. Daily volumes are reset at each shard's close, from its record. Where the notes and the text below name `EOD_CUT`, the ledger or the run's reset, [requirements.md](requirements.md) Rules EOD-1a, EOD-2, EOD-8 and EOD-11 are the reference.
>
> **As implemented (T-0238 to T-0248).** This design predates the implementation; where they differ, [requirements.md](requirements.md) Rule EOD-1a is the reference. In particular: the end-of-day run (`EndOfDayRun`, session layer) has three triggers (`market.eod.trigger`: `SCHEDULE`, `MANUAL`, `ADMIN_CUT` with `market.eod.admin-cut-time`); it sends `CANCEL_ALL_DAY` and `EOD_CUT` through the matching command path (no sequencer injection port, T-0247) and settles up to the `EOD_CUT` marker; the daily volume counters are reset by each run. `market.eod.trigger-mode` and `market.eod.reset-time` are retired (T-0248).

> **As implemented (T-0307, ADR 049 §2).** Settlement reads two sources where RFQ runs: matching's events and the RFQ event journal (or, without persistence, the RFQ legs the session layer keeps in memory). The run sends the RFQ engine an `EOD_CUT` after matching's, and each source is read up to its own marker, with its own markers (T-0599: no recorded cuts). Both go into **one** settlement file per date, so an account's position in an instrument counts its RFQ trades and its order-book fills together. The RFQ source's floor is recorded on the first start of the release, so RFQ trades journaled before it are not settled. See requirements.md Rule EOD-1a, "RFQ trades, as implemented".

---

## Summary

End-of-day processing is handled by a dedicated `market-eod` module that is fully isolated from the matching, session, and sequencer layers. It supports two trigger modes — scheduled close (detected by tailing the event log for a `MarketStateChangedEvent` with state `CLOSED`) and administrative cut (wall-clock schedule) — and two settlement modes: EOD batch and continuous rolling T+N. At cut time, the EOD controller synchronously injects a `CancelAll(Day)` followed by an `EOD_CUT` marker into the sequencer's command injection API. The EOD processor then tails the event log from the start of the business day, accumulates fill and bust/correction events up to the `EOD_CUT` position, and writes a settlement file atomically. A flat-file watermark co-located with the settlement output directory tracks the last committed log position, enabling deterministic crash recovery with a full replay from the day start. (T-0599, ADR 062: no longer; each date's events are found from its day-end records, and nothing is saved but the settlement files.) A separately scheduled continuous settlement job resolves fills by T+N settlement date independently of the EOD cut trigger.

---

## Scope

### In Scope

- Two trigger modes: scheduled close (via `CLOSED` event in the event log) and administrative cut (wall-clock `market.eod.admin-cut-time`)
- `CancelAll(Day)` and `EOD_CUT` marker injection via the sequencer's command injection API (synchronous; assigned consecutive sequence numbers)
- Event log tailing via the standard log tailer interface; audit store fallback when the event log is not directly accessible
- Settlement position accumulation: fill events accumulated, bust and correction events applied, per Rule EOD-4
- Two settlement modes: EOD batch and continuous (rolling) T+N, independently configurable per instrument
- Atomic settlement file write (temp-then-rename); default CSV format; pluggable format interface
- No watermark (T-0599): each date's events are found from its day-end records; the settlement file is the only thing written
- Post-snapshot bust/correction correction record generation (separate file, `requiresManualHandling=true`)
- `DailyVolumeStore` reset at configured `market.eod.reset-time`, independent of settlement pipeline
- Crash recovery: the run started again finds the same events from the day-end records (T-0599)
- Observability: metrics counters and log events as specified in Rule EOD-15
- Business calendar support for T+N settlement date adjustment
- Multiple instruments per shard with different settlement lag values (Rule EOD-13)
- Manual operator trigger of administrative cut via the operator admin API (Feature 021)

### Out of Scope

- Trade-level CCP clearing submission (v2) — in v1, operators use the drop copy stream (Feature 017, `TradeCaptureReport` 35=AE) for individual trade records; the EOD net position summary file supplements but does not replace the trade-level record for CCP clearing purposes
- Per-instrument trigger-mode mixing within a single shard (requires separate shard assignment)
- Automatic `PositionStore` reset (positions are cumulative; operator resets only via admin command per Feature 018 Rule RL-ADMIN-2)
- GUI or CLI beyond the admin API integration point
- Settlement file delivery acknowledgement tracking

---

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| EOD controller placement | A: Host the EOD controller inside `market-eod` itself. The module owns both the scheduling/injection logic and the settlement computation, connecting to the sequencer's command injection API. | Single module with a defined lifecycle responsibility: schedule, inject, compute, write. Avoids distributing EOD concerns across modules with no isolation benefit. |
| CLOSED transition discovery | A: The matching layer emits a `MarketStateChangedEvent` (including `CLOSED`) to the event log. `market-eod` tails the event log and detects the `CLOSED` event there. | The `CLOSED` event is ordered correctly relative to the last fills, making the trigger position deterministic. Consistent with how `market-eod` already reads fills from the event log. No separate IPC channel needed. |
| Watermark durability store (superseded by T-0599: no watermark) | B: Store the EOD watermark as a flat file on local disk alongside the settlement output directory, written atomically using temp-then-rename when the settlement file is written successfully. | Zero infrastructure dependency; consistent with the atomic-rename pattern used for the settlement file itself. Single checkpoint on settlement file write: either file and watermark both exist, or neither exists and the full pass replays. |
| Continuous settlement T+N job trigger | B: Run the continuous settlement job on a separate configurable wall-clock schedule (`market.eod.continuous-settlement-time`), independent of the `EOD_CUT` trigger. | Clean separation of EOD cut (administrative boundary) from settlement maturity (date-driven). Allows continuous settlement to run pre-market regardless of when the EOD cut occurs. |
| Sequencer injection acknowledgement | A: Synchronous — the EOD controller calls the sequencer's command injection API and blocks until the sequencer returns the assigned sequence numbers for both `CancelAll(Day)` and `EOD_CUT` commands. The EOD processor begins tailing from that confirmed position. | Consistent with Feature 022 admin command pattern; guarantees consecutive sequence numbers in a single operation; provides a deterministic starting position for the accumulation pass. |
| Watermark checkpoint granularity (superseded by T-0599) | B: No mid-run checkpointing during the accumulation pass. Write the watermark exactly once, atomically with the settlement file on successful completion. | Clean recovery invariant: either the settlement file and watermark both exist (complete run), or neither exists (replay from day start). No partial-run state to reason about. |
| `gtc-carry-over` default | `true` — GTC orders survive the business-day boundary by default. The `CancelAll(Day)` TIF-filter scope is `{Day, past-expiry GTD}` under the default; the explicit `false` setting widens the scope to `{Day, GTC, past-expiry GTD}`. | The `true` default matches the FIX 4.4 specification of `TimeInForce=GTC` ("Good Till Cancelled", not "Good Till End-of-Day") and industry convention (NYSE, Nasdaq, LSE all carry GTC across days). Operators with single-day-session venues set `gtc-carry-over=false` explicitly. See [ADR-019](../../system/decisions/019-gtc-carry-over-default.md). Pre-existing F-029 system tests authored against the prior `false` default require an explicit `gtc-carry-over: false` override in their test profile. |

---

## Implementation Approach

`market-eod` contains two independent components: the **EOD Controller** and the **EOD Processor**.

### EOD Controller

The EOD Controller runs a scheduled wall-clock timer and/or monitors the event log for `MarketStateChangedEvent(CLOSED)`, depending on `market.eod.trigger-mode`.

**Scheduled-close mode:** The controller tails the event log. When a `MarketStateChangedEvent` with state `CLOSED` is encountered for one or more instruments in the shard, the controller proceeds immediately to command injection for those instruments.

**Administrative-cut mode:** The controller fires at `market.eod.admin-cut-time`. It does not wait for a `CLOSED` event; it proceeds immediately to command injection while the instrument remains in `CONTINUOUS`.

**Command injection (both modes):** The controller calls the sequencer's command injection API synchronously, requesting two consecutive entries:
1. `CancelAll(Day)` — instructs the matching layer to cancel all resting orders within a TIF-filtered scope. The scope filter is governed by `market.sessions.gtc-carry-over` per Rule EOD-3:
   - **Default (`gtc-carry-over: true`)** — the matching layer's existing TIF-filter retains GTC orders. Scope cancelled: `TimeInForce=Day` plus `TimeInForce=GTD` whose expiry date is on or before the cut date. GTC orders are preserved across the business-day boundary, matching FIX 4.4 GTC semantics and industry convention (see [ADR-019](../../system/decisions/019-gtc-carry-over-default.md)).
   - **Explicit `gtc-carry-over: false`** — the TIF-filter additionally includes `TimeInForce=GTC`, which is then cancelled equivalently to Day. The implementation is the same `CancelAll(Day)` command path; only the scope filter widens. This setting is appropriate for single-day-session venues without overnight risk infrastructure.
2. `EOD_CUT` marker — carries business date, instrument scope, and nanosecond cut timestamp

The call blocks until the sequencer returns the assigned sequence numbers for both commands. The controller records the `EOD_CUT` sequence number and passes it to the EOD Processor as the cut position. A single atomic injection call guarantees consecutive sequence numbers and prevents any other command from interleaving between the two.

**DailyVolumeStore reset:** The controller fires a separate reset signal to the session layer at `market.eod.reset-time`, independent of the injection path and independent of settlement pipeline completion. When `market.eod.reset-time` is absent, Feature 018 Rule DV-2 market-open reset applies.

### EOD Processor

The EOD Processor reads each source from the day-end record of the trading day before the date up to the record that ends it (T-0599; the original design tailed from the start of the business day or a watermark). It processes events sequentially:

- **Fill events:** accumulate `longQty` and `shortQty` per `(accountId, instrumentId)` pair
- **Bust events:** reverse the original fill's contribution from the running totals
- **Correction events:** reverse the original fill, apply the corrected fill values

When the `EOD_CUT` marker is encountered, accumulation stops. The processor computes net positions for all `(accountId, instrumentId)` pairs with non-zero activity, invokes the configured `SettlementFormat` implementation, writes a temporary file, and renames it atomically to the final settlement file path. The watermark flat file is written atomically alongside the settlement file using the same temp-then-rename pattern. Note: atomic rename (`Files.move` with `ATOMIC_MOVE`) is guaranteed on local POSIX filesystems only. On network filesystems (NFS, SMB), operators must use a local staging path and copy-then-verify rather than atomic rename (see Rule EOD-6).

**Post-snapshot bust/correction:** Once the settlement file has been written, any subsequently detected bust or correction for a same-day fill produces a correction record file written to `market.eod.correction-output-dir`. This file carries `requiresManualHandling=true`, fill identity, original settlement values, corrected values, operator identity, and correction timestamp. The original settlement file is never modified.

**Settlement file existence guard:** Before writing, the processor checks whether the target settlement file already exists. If it does, the processor logs WARN and does not overwrite. Operators must manually remove the existing file before triggering a re-run.

### Continuous (Rolling) Settlement Job

> **Superseded by T-0253.** There is no continuous settlement job: a `CONTINUOUS` instrument's fills are written by the end-of-day run into the settlement file of the date they mature (Feature 029 Rule EOD-1a, "Settlement modes"). The keys `market.eod.continuous-settlement-*` are retired.

A separate scheduled job runs at `market.eod.continuous-settlement-time`. It scans all fill records whose computed `settlementDate` (= `executionDate + settlementLagDays`, adjusted for business calendar) equals the current business date. It produces a settlement file for those fills only, using the same atomic-write and pluggable-format pipeline as the EOD batch path. Fills whose settlement date falls on a non-business day are deferred to the next configured business day per `market.eod.business-calendar`. This job is independent of the `EOD_CUT` trigger.

### Module Isolation

`market-eod` depends only on `market-api` (domain types, event schemas) and the audit store interface. It has no compile-time dependency on `market-session`, `market-matching`, `market-sequencer`, or `market-transport`. It reads fill and bust/correction data from the event log tailer or the audit store; it writes only to the settlement output directory and the correction record directory; it communicates cut intent exclusively via the sequencer's command injection API.

---

## Data Flow

### Scheduled-Close Trigger Path

```mermaid
sequenceDiagram
    participant EL as Event Log
    participant EC as EOD Controller
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant EP as EOD Processor
    participant FS as Settlement Output Dir

    Note over EL: TradingScheduler fires POST_CLOSE → CLOSED transition
    ML->>EL: append MarketStateChangedEvent(CLOSED)
    EC->>EL: tail event log (detect CLOSED event)
    EC->>EC: log eod.run.started (trigger=SCHEDULED_CLOSE)
    EC->>SEQ: inject [CancelAll(Day), EOD_CUT] synchronously
    Note over SEQ: assign consecutive seq# N and N+1, append both to command log
    SEQ-->>EC: return {cancelAllSeqNo=N, cutSeqNo=N+1}
    EC->>EC: log eod.cut.injected
    Note over ML: apply CancelAll(Day) at seq# N — cancel Day and past-GTD orders
    Note over ML: apply EOD_CUT at seq# N+1 — pass-through, append to event log
    ML->>EL: append CancelledEvents for all Day and past-GTD orders
    ML->>EL: append EOD_CUT event (seq# N+1, businessDate, cutTimestamp)
    EC->>EP: start accumulation pass (cutSeqNo=N+1)
    EP->>EL: read from the previous day's day-end record (T-0599)
    loop for each event up to and including EOD_CUT at seq# N+1
        EL-->>EP: FillEvent, BustEvent, CorrectionEvent, or EOD_CUT
        EP->>EP: accumulate position totals (Rule EOD-4)
    end
    EP->>EP: compute net positions per (accountId, instrumentId)
    EP->>FS: write temp file via SettlementFormat
    EP->>FS: rename temp to settlement_{date}_{shardId}.csv (atomic)
    EP->>FS: no watermark (T-0599)
    EP->>EP: log eod.settlement.file.written
    EP->>EP: log eod.run.completed
```

### Administrative-Cut Trigger Path (24/7 Markets)

```mermaid
sequenceDiagram
    participant SC as Wall-Clock Scheduler
    participant EC as EOD Controller
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant EL as Event Log
    participant EP as EOD Processor
    participant FS as Settlement Output Dir

    SC->>EC: fire at market.eod.admin-cut-time
    EC->>EC: log eod.run.started (trigger=ADMIN_CUT)
    Note over ML: instrument remains in CONTINUOUS — trading continues
    EC->>SEQ: inject [CancelAll(Day), EOD_CUT] synchronously
    Note over SEQ: assign consecutive seq# N and N+1, append both to command log
    SEQ-->>EC: return {cancelAllSeqNo=N, cutSeqNo=N+1}
    EC->>EC: log eod.cut.injected
    Note over ML: apply CancelAll(Day) at seq# N (matching thread)
    Note over ML: apply EOD_CUT at seq# N+1 (pass-through)
    ML->>EL: append CancelledEvents and EOD_CUT event
    Note over ML: subsequent commands (seq# N+2+) belong to next business day — processed normally
    EC->>EP: start accumulation pass (cutSeqNo=N+1)
    EP->>EL: read from the previous day's day-end record (T-0599)
    loop for each event up to and including EOD_CUT at seq# N+1
        EL-->>EP: FillEvent, BustEvent, CorrectionEvent, or EOD_CUT
        EP->>EP: accumulate position totals
    end
    Note over EP: fills after seq# N+1 belong to next day — not included
    EP->>EP: compute net positions per (accountId, instrumentId)
    EP->>FS: write temp file, rename to settlement_{date}_{shardId}.csv
    EP->>FS: no watermark (T-0599)
    EP->>EP: log eod.settlement.file.written
    EP->>EP: log eod.run.completed
```

### Continuous (Rolling) Settlement Job

```mermaid
sequenceDiagram
    participant SC as Wall-Clock Scheduler
    participant CSJ as Continuous Settlement Job
    participant EL as Event Log (or Audit Store)
    participant CAL as Business Calendar
    participant FS as Settlement Output Dir

    SC->>CSJ: fire at market.eod.continuous-settlement-time
    CSJ->>EL: scan fill records for shard (all business days with unsettled fills)
    loop for each fill record
        CSJ->>CAL: compute settlementDate = executionDate + settlementLagDays (adjust for holidays)
        alt settlementDate == today
            CSJ->>CSJ: include fill in today's rolling settlement
        else settlementDate in future
            CSJ->>CSJ: defer — will be picked up on that future date
        else fill already busted
            CSJ->>CSJ: exclude (bust already applied per Rule EOD-4)
        end
    end
    CSJ->>CSJ: group included fills by (accountId, instrumentId, settlementDate)
    CSJ->>FS: write temp rolling settlement file via SettlementFormat
    CSJ->>FS: rename temp to settlement_{today}_{shardId}.csv (atomic)
    CSJ->>CSJ: log eod.settlement.file.written
    CSJ->>CSJ: log eod.run.completed
```

### Crash Recovery

```mermaid
sequenceDiagram
    participant EC as EOD Controller
    participant EP as EOD Processor
    participant EL as Event Log
    participant FS as Settlement Output Dir
    participant SEQ as Sequencer

    Note over EP: process restarted mid-EOD run
    Note over EC: Step 1 — CancelAll(Day) injection check (always runs first)
    EC->>EL: check whether EOD_CUT at expected seq# N+1 exists in command log
    alt EOD_CUT absent (sub-case A: crashed before EOD_CUT injection)
        EC->>SEQ: re-inject CancelAll(Day) and EOD_CUT at new sequence numbers
        Note over EC: CancelAll(Day) re-injection is no-op for already-cancelled Day orders
    else EOD_CUT already present (sub-case B: crashed after EOD_CUT injection)
        EC->>EC: no re-injection needed — proceed to settlement file recovery
    end
    Note over EP: Step 2 — settlement file recovery (sub-case B only)
    EP->>FS: check settlement file existence at target path
    alt settlement file exists
        EP->>EP: run already complete — log INFO, do nothing
    else settlement file absent
        EP->>FS: find the date's day-end records (T-0599)
        alt original design: a watermark file exists
            EP->>EP: resume from position W (no watermark since T-0599)
            EP->>EL: tail from position W
            loop for each event from W to EOD_CUT
                EL-->>EP: FillEvent, BustEvent, CorrectionEvent, or EOD_CUT
                EP->>EP: accumulate position totals (no re-processing before W)
            end
        else original design: no watermark file
            EP->>EL: tail from beginning of business day
            loop for each event from day-start to EOD_CUT
                EL-->>EP: FillEvent, BustEvent, CorrectionEvent, or EOD_CUT
                EP->>EP: accumulate position totals from scratch
            end
        end
        EP->>EP: compute net positions
        EP->>FS: write temp file, rename to final settlement file (atomic)
        EP->>FS: no watermark (T-0599)
        EP->>EP: log eod.settlement.file.written, eod.run.completed
    end
```

---

## Error Handling

| Condition | Detected By | System Action | Actor Sees |
|-----------|-------------|---------------|------------|
| Sequencer injection fails (sequencer unavailable) | EOD Controller — synchronous call returns error | EOD Controller retries with backoff; logs `eod.run.failed` after max retries; EOD run does not proceed until injection succeeds | Operator sees `eod.run.failed` log event; no settlement file written |
| `CancelAll(Day)` injection succeeds but process crashes before `EOD_CUT` injection | EOD Controller on restart — scans log for `EOD_CUT` at expected position | Controller detects `EOD_CUT` absent; re-injects both commands at new sequence numbers; matching layer applies `CancelAll(Day)` as no-op (already-empty Day orders); `EOD_CUT` establishes new cut position | No externally visible effect; recovery is transparent |
| Settlement file already exists at target path (re-run scenario) | EOD Processor on pre-write check | Processor logs WARN, does not overwrite; run aborts | Operator must manually remove or rename the existing file before triggering re-run |
| Event log read error during accumulation pass | EOD Processor | Log `eod.run.failed`; settlement file not written; watermark not advanced; full replay attempted on next trigger | Operator sees `eod.run.failed` log event with error detail (T-0599: there is no watermark; the date's events are found again from its day-end records) |
| Bust event arrives before settlement file is written (pre-snapshot window) | EOD Processor — encountered sequentially in event log | Applied to running position totals; fill contribution reversed; settlement output reflects net-of-bust position | Settlement file is accurate without operator intervention |
| Bust event arrives after settlement file is written (post-snapshot window) | EOD Processor — watermark at or past `EOD_CUT` position, settlement file present | Processor writes correction record file (`settlement_{date}_{shardId}_correction_{seqNo}.csv`) with `requiresManualHandling=true`; logs `eod.correction-record.written` WARN | Operator notified via WARN log; clearing counterparty must be notified out-of-band (T-0599: there is no watermark; the date's events are found again from its day-end records) |
| Empty business day (no fills executed) | EOD Processor — zero rows accumulated | Settlement file written with header only (zero data rows); `eod.settlement.file.written` logged with row count 0 | Normal outcome; no error; operator sees zero-row file |
| Continuous mode: fill settlement date falls on non-business day | Continuous Settlement Job — calendar lookup | Settlement date adjusted to next configured business day; fill deferred until that date | Fill appears in settlement file on the adjusted date |
| Continuous mode: no trading calendar configured | Continuous Settlement Job | Monday to Friday are business days; no closed dates (T-0240: the business calendar is the venue's trading calendar) | Fill settles N trading days after execution; weekends are skipped |
| `market.eod.output-dir` not writable | EOD Processor on first write attempt | Log `eod.run.failed` with I/O error detail; no partial file left at final path (temp-then-rename means partial write stays in temp location) | Operator must fix directory permissions; re-trigger run manually |
| Shard contains mixed trigger modes | Configuration validation at startup | Process refuses to start; operator must reassign instruments with different trigger requirements to different shards | Startup error logged; operator corrects instrument-to-shard assignment in config |
| `EOD_CUT` marker encountered for a business date different from the current controller's expected date | EOD Processor | Log WARN; treat as a stale marker from a prior run; continue tailing for the current date's marker | Operator sees WARN; no settlement file produced until the correct marker is encountered |
| Clock skew between EOD controller and sequencer | EOD Controller | `cutTimestamp` in the `EOD_CUT` marker reflects the controller's clock; the definitive boundary is the log position, not the timestamp; no corrective action needed | No impact on settlement correctness; timestamp is informational only |
| Crash recovery: `EOD_CUT` marker in log but watermark absent | EOD Processor | Full replay from beginning of business day; accumulation completes; settlement file and watermark written normally | No operator intervention required; recovery is transparent (T-0599: there is no watermark; the date's events are found again from its day-end records) |
| Settlement run fails after partial accumulation | EOD Processor | `eod.run.failed` logged; no settlement file written (temp file discarded); watermark not advanced; full replay from watermark (or day start) on next trigger | Operator sees `eod.run.failed`; prior settlement file (if any) is not modified (T-0599: there is no watermark; the date's events are found again from its day-end records) |

---

## Open Questions

None. All design decisions have been resolved and recorded in the Derivation Notes table above.

---

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Updated `CancelAll(Day)` scope description in the EOD Controller section to reflect the new `gtc-carry-over=true` default; added derivation note documenting the default flip with ADR-019 cross-reference and the test-profile override requirement. | T-0025 (F-035 design review T1-4) |