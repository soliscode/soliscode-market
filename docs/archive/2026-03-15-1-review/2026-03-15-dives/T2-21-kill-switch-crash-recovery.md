# Dive: T2-21 — Kill Switch Crash Recovery Behavior

**Synthesis issue:** T2-21
**Feature affected:** Feature 020 — Kill Switch
**Files:** `docs/system-design/features/020-kill-switch/requirements.md`, `design.md`

---

## Issue Summary

`KillSwitchRegistry` is explicitly in-memory (Rule KS-13). The design acknowledges that blocks are lost on session layer restart and expects the operator to re-issue. However, no AC covers this scenario, no startup log warning enumerates which targets were blocked, and no operator runbook is documented. The operational risk: a kill switch applied during a live market incident is silently cleared when the session layer crashes, and the blocked participant reconnects unimpeded.

---

## Expanded Explanation

### What the current design says

Rule KS-13 and the Error Handling table both state that on session layer restart the registry starts empty and the operator must re-issue any active blocks. The design's rationale — "a session layer restart already disconnects all clients; the operator has full control during the reconnection window" — is sound in principle but makes a key assumption: **the operator knows which targets were blocked before the crash.**

If the session layer crashes without a clean shutdown (SIGKILL, OOM, hardware fault), the operator's only way to discover which targets were blocked is:
1. Recall from memory or notes
2. Search application logs for past `BLOCK_TARGET` commands
3. Check the admin API `/admin/kill-switch/blocked` — which will now return empty

None of these are reliable under the pressure of a live incident. The participant's misbehaving algo reconnects, begins submitting orders, and trading resumes before the operator has reassembled the picture.

### The race window on restart

Even if the operator is watching alertly, there is an unavoidable window:

```
t=0  Session layer crashes
t=1  Session layer restarts; KillSwitchRegistry = {}
t=2  Blocked FIX client detects TCP disconnect, starts reconnect loop
t=3  FIX Logon from blocked client arrives at session layer
t=4  Session layer accepts Logon (no block in registry)
t=5  Operator observes restart, begins re-issuing kill switches
t=6  Operator re-issues block for client
t=7  Block re-applied to KillSwitchRegistry
```

Between t=3 and t=7, the participant is unblocked and can submit orders. At 10 000 orders/s, that is a potentially significant exposure window. A sophisticated or automated participant may exploit this window intentionally.

### Missing acceptance criteria

The design has no AC that:
- Verifies the registry is empty after restart
- Verifies that a startup WARN log is emitted at restart (so ops can act immediately)
- Verifies the operator re-issue workflow (idempotency of re-applying a block)
- Tests the reconnect-before-reblock scenario as an explicitly documented limitation

Without an AC, implementors have no test obligation to verify the behavior, and it is easy for the behavior to drift (e.g., a well-meaning implementor adds accidental persistence via a state file without documenting it).

---

## How Similar Systems Handle This

### CME Globex — Mass Cancel (MassActionRequest, tag 1373)

CME's kill switch equivalent is `MassActionRequest` with `MassActionType=7` (CancelAllOrders). This cancels resting orders but **does not persist a block**. CME's model relies on the Risk Management Gateway (RMG) layer — a separate, stateful process — to enforce firm-level blocks. The RMG persists block state durably and survives session-layer restarts. The session layer itself is stateless with respect to blocks.

**Lesson:** CME separates the cancel action (stateless, sequenced) from the block enforcement (stateful, persisted in a dedicated risk layer). The session layer is not the right place to store durable block state.

### ICE — Pre-Trade Risk Controls

ICE's kill switch is implemented at the ICE Risk Management layer, which is a standalone service with its own durable state (database-backed). Session-layer crashes do not clear risk state because the risk layer is a separate process with independent lifecycle. FIX sessions cannot become active until the risk layer confirms participant status.

**Lesson:** Risk enforcement state (blocks) lives in a dedicated process/store with a different failure domain from the FIX session handler.

### LSEG (London Stock Exchange) — Participant Suspension

LSEG's market surveillance system maintains participant suspension state in a dedicated database. When a participant is suspended, the state is durable. Session reconnects are checked against the suspension database before Logon is accepted. A session crash does not clear suspension state.

**Lesson:** LSEG enforces the block at the Logon acceptance point, not at order submission time. Suspension state is database-backed and survives any process crash.

### FIX Trading Community — Pre-Trade Risk Management Guidelines

The FTC risk management specification distinguishes two kill switch modes:

| Mode | Persistence | Use case |
|------|-------------|---------|
| **Soft kill** | In-memory; lost on restart | Transient throttle or capacity control |
| **Hard kill** | Durable; survives restart | Regulatory suspension, compliance block, runaway algo containment |

The guideline recommends that kill switches triggered by compliance or regulatory concerns be "hard" (persistent), while operational throttles can be "soft". The current design implements only the soft variant.

### Knight Capital Incident (2012) — Lessons

The Knight Capital runaway algo incident illustrates the cost of unreliable kill mechanisms. Knight's internal kill switch required manual re-activation steps when the system was partially reset, creating repeated windows during which the runaway algo reactivated. The core lesson: **a kill switch whose state is lost during the remediation process is not a reliable safety tool.** The system must make it impossible for the blocked participant to re-enter unnoticed, even during a restart.

---

## Design Options

### Option A — Formalize in-memory behavior with startup WARN + metric (recommended for v1)

Accept the in-memory-only design. The current rationale ("restart disconnects all clients; operator controls reconnection") is valid for v1. The gap is not the policy — it is the **observability** and **testability** of that policy.

Required additions:

1. **Startup WARN log**: On `KillSwitchRegistry` initialization, emit unconditionally:
   > `WARN: KillSwitchRegistry initialized empty — any kill switch blocks active before this restart are no longer in effect. Re-issue via /admin/kill-switch/{scope}/{id} if required.`
   This fires on every restart, making it impossible to miss in logs.

2. **Metrics**: Expose `kill-switch.blocked.sessions`, `kill-switch.blocked.firms`, `kill-switch.blocked.accounts` as Micrometer gauges. Ops dashboards can alert when any gauge drops to zero from a previously non-zero value.

3. **AC-KS-25**: On session layer restart, `KillSwitchRegistry` contains no blocks; a WARN is emitted at startup; all `kill-switch.blocked.*` gauges read zero.

4. **AC-KS-26**: A participant who was blocked before an unplanned session layer restart can reconnect via FIX Logon without being rejected; this is an explicitly documented v1 limitation (not a silent success or a silent failure).

5. **Operator runbook note** in `design.md`:

   > **Post-restart workflow:** After any unplanned session layer restart —
   > (1) Check logs for `WARN: KillSwitchRegistry initialized empty` at the restart timestamp.
   > (2) Check `kill-switch.blocked.*` gauge metrics; a drop to zero from non-zero signals active blocks were cleared.
   > (3) Re-issue required kill switches via `POST /admin/kill-switch/{scope}/{id}` **before** re-opening FIX connectivity to reconnecting participants (e.g., before lifting a network-layer hold or before acknowledging Logon from the affected sessions).

This option preserves current simplicity and layer isolation. The session layer does not depend on any persistence store.

### Option B — Persist block state to the audit database (v1.1 enhancement)

Persist `KillSwitchRegistry` state in a new Flyway-managed table in the same database as `market_trade_records`. On startup, load the table before accepting FIX Logons.

```sql
CREATE TABLE kill_switch_blocks (
    scope        VARCHAR(16)  NOT NULL,  -- 'SESSION', 'FIRM', 'ACCOUNT'
    target_id    VARCHAR(64)  NOT NULL,  -- sessionId, firmId, or accountId
    activated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    activated_by VARCHAR(64),            -- operator identifier
    PRIMARY KEY (scope, target_id)
);
```

Pros:
- Blocks survive session layer crashes
- Operator runbook is simpler: re-issue only needed for intentionally removed blocks
- Aligns with LSEG and ICE industry practice

Cons:
- Adds a DB dependency to `market-session` (currently annotation-free, no persistence imports)
- Startup ordering: session layer must read DB before accepting connections — new failure mode
- Layer isolation violation unless DB access is injected via `market-app`
- Topology A has no DB; blocks must fall back to in-memory (two code paths)

Appropriate for v1.1 if regulatory kill switch durability becomes a requirement.

### Option C — Lightweight state file (lightweight middle ground)

Write a small JSON state file on every `block`/`unblock` operation. On restart, read and restore. No DB dependency.

Pros: Simple; no schema; no migration.

Cons: File durability weaker than DB; partial writes on crash may corrupt state; adds a config key for path and a new failure mode (file unreadable at startup). Not recommended when a database is already present.

---

## Recommendation

**Adopt Option A for v1.**

The in-memory-only choice is correct. The problem is purely the lack of an AC, the absence of a startup warning, and missing metrics. These additions make the limitation explicit and observable at zero implementation cost.

Concrete changes to make:

| File | Change |
|------|--------|
| `requirements.md` | Add AC-KS-25 (registry empty + WARN on restart) and AC-KS-26 (restart-cleared-block is a documented limitation, not a gap in test coverage) |
| `design.md` | Add startup WARN log specification to `KillSwitchRegistry` section; add metrics (`kill-switch.blocked.*` gauges); add post-restart operator runbook; add Option B to Open Questions as a v1.1 enhancement |

**Do not add database persistence in v1.** The layer isolation benefit of keeping `market-session` persistence-free outweighs the safety benefit, especially since the startup WARN + metrics + operator runbook close the observability gap that makes the current design operationally unsafe.
