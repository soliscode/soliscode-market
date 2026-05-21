# Dive: T1-4 — `pool-exhaustion-policy: ALLOCATE` Contradicts Allocation-Free Mandate

**Date:** 2026-03-15
**Source:** 2026-03-14 synthesis report, T1-4
**Reviewers that flagged it:** consistency, latency, architecture

---

## The Exact Error

`docs/system-design/system/architecture.md §5.2`, line 793:

```
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` (reject order with `OrdRejReason=99`)
  or `ALLOCATE` (fall back to heap allocation with warning); default `REJECT` |
```

Every other document that specifies this config key lists the valid values as **`REJECT`** and **`THROW`**:

| Document | Values stated |
|----------|---------------|
| `features/001-clob-matching-engine/requirements.md` Rule 11 | `REJECT`, `THROW` |
| `features/001-clob-matching-engine/design.md` error-handling table | `REJECT`, `THROW` |
| `tech-design/reference/java-conventions.md` OrderManager note | `REJECT` \| `THROW` |
| `tech-design/concurrency.md` pool inventory table | `REJECT` (default) or `THROW` |

`ALLOCATE` appears **only in `architecture.md §5.2`** and nowhere else. It was not an intentional design choice — it is an editing error.

---

## Two Errors in One Line

The architecture.md line contains a second inconsistency beyond the `ALLOCATE` value:

| Field | architecture.md §5.2 | Feature 001 Rule 11 (authoritative) |
|-------|---------------------|-------------------------------------|
| `REJECT` rejection code | `OrdRejReason=99` | `OrdRejReason=0` |
| Second valid value | `ALLOCATE` | `THROW` |

`OrdRejReason=99` is the FIX 4.4 "Other" catchall. Feature 001 Rule 11 specifies `OrdRejReason=0` ("Broker/Exchange Option" — the standard code for internal policy rejections). Feature 001 owns the matching behaviour, so it is authoritative; architecture.md's config schema should describe the behaviour consistently.

---

## Why `ALLOCATE` is Dangerous

### Violates N-03 (allocation-free hot-path mandate)

`constitution.md §3 N-03`:
> "In Topology B/C the execution critical path (inbound queue → matching → outbound queue) must not allocate heap objects per order."

`ALLOCATE` on pool exhaustion would cause the matching thread to call `new OrderState()` on the critical path — a direct violation. In a sustained high-order-rate environment, this triggers GC pressure on the thread with the tightest latency budget in the system.

### Violates the anti-pattern explicitly called out in the constitution

`constitution.md §4 Anti-patterns`:
> "Allocate per-order on the matching hot path. Pre-allocate or use object pools."

`ALLOCATE` is precisely this anti-pattern. A config key that enables it — even if "with a warning" — is a footgun: an operator could configure it in production believing they are enabling a graceful degradation mode, when they are actually disabling the primary GC protection.

### Creates an undetectable performance degradation path

`REJECT` and `THROW` both fail loudly: the client gets a rejection, or the instrument halts. `ALLOCATE` fails silently from the operator's perspective — orders are processed normally, but the matching thread begins allocating heap on every order beyond pool capacity. GC pauses manifest as latency spikes with no direct causal signal in the metrics.

### The pool-sizing startup check makes `ALLOCATE` doubly wrong

`MarketConfigValidator` enforces `pool-size ≥ max-resting-orders` at startup and refuses to start if violated. Under normal operation (pre-trade Rule R-2 limits resting orders to `max-resting-orders`), pool exhaustion cannot occur. If it does occur, it means either (a) a bug in pool claim/release accounting, or (b) a misconfigured pool size that the startup check should have caught. In either case, silent heap fallback is the wrong response — REJECT (clean client error) or THROW (forced operator intervention) are both preferable.

---

## How Other Systems Handle Pool Exhaustion on a Latency-Critical Thread

### LMAX Disruptor
The Disruptor ring buffer is a fixed-size pre-allocated structure. On overflow, `tryPublish()` returns `false`. The producer is responsible for handling backpressure — there is no "fall back to heap" mode. The design philosophy: bounded resources are part of the contract; hiding exhaustion behind heap fallback masks capacity problems.

### Aeron (media driver)
Aeron's term buffers and publication limits are fixed at creation. If the publication limit is hit, the publisher receives `BACK_PRESSURED` or `NOT_CONNECTED` — never a silent heap allocation. This makes capacity exhaustion visible in metrics immediately.

### Chronicle Queue
Chronicle Queue pre-allocates memory-mapped segments. When a segment is full, it rolls to a new mapped file — but this is a pre-allocated, bounded operation, not an `OutOfMemoryError`-risking heap allocation. The roll is visible in metrics.

### High-performance trading engines (industry)
All production-grade matching engines I am aware of use one of:
- **Reject-with-code** (client gets an error; operator sees the rejection metric spike)
- **Fail-fast** (the instrument halts; operator is paged; pool size is fixed at restart)

Neither allows silent heap fallback on the matching thread. The FIX protocol's `OrdRejReason` codes exist precisely so that temporary resource exhaustion can be communicated cleanly to the client.

---

## Recommendation

### Primary fix — architecture.md §5.2

Replace the `pool-exhaustion-policy` row with:

```
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` (reject order with `OrdRejReason=0,
  Text="Order pool exhausted"`) or `THROW` (throw `PoolExhaustedException`; instrument halts,
  FATAL logged, operator must intervene); default `REJECT`. `ALLOCATE` is **not** a valid value —
  heap fallback on pool exhaustion is prohibited on the matching thread (constitution §3 N-03). |
```

This is the only file that needs to change. All other documents already have the correct `REJECT` / `THROW` values and agree on `OrdRejReason=0`.

### No redesign needed

This is a pure documentation correction. The actual design (from Feature 001 requirements and design, java-conventions, and concurrency.md) is correct and internally consistent. Only architecture.md §5.2 is wrong.

---

## Files to Change

| File | Change |
|------|--------|
| `docs/system-design/system/architecture.md` §5.2 line ~793 | Replace `ALLOCATE` with `THROW`; correct `OrdRejReason=99` to `OrdRejReason=0`; add explicit note that `ALLOCATE` is invalid |
