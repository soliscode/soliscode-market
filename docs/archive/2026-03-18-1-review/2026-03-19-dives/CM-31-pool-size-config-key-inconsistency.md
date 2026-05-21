# CM-31 Dive: Config Key Inconsistency — pool-size vs order-state-pool-size

> Date: 2026-03-20
> Source: docs/tech-design/synthesis.md (2026-03-19 second pass)
> Severity: Tier 1 — Must Fix Before Implementation

---

## 1. Issue Statement (as recorded in synthesis)

`java-conventions.md` Appendix C (Allocation Contract) uses config key
`market.matching.pool-size` in its pool sizing table. `build-and-test.md` §6
heap sizing formula also uses `market.matching.pool-size`. However, every
module and feature design that references the pool config key uses
`market.matching.order-state-pool-size`: `market-matching.md`, Feature 001,
Feature 002, Feature 007, Feature 009, Feature 023, Feature 024. There is no
document that defines `market.matching.pool-size` as correct, and no migration
note explaining the discrepancy. If implemented as-is, one set of references
will read from a config key that has no assigned value and will silently fall
back to a default, causing the pool to be incorrectly sized.

---

## 2. Actual State (re-read 2026-03-20)

The inconsistency is **confirmed and precisely located**. There are exactly two
erroneous references:

| Location | Line | Erroneous key | Correct key |
|----------|------|--------------|-------------|
| `java-conventions.md` §A.3 Matching thread pre-allocation table | 289 | `market.matching.pool-size` | `market.matching.order-state-pool-size` |
| `build-and-test.md` §6 heap sizing guidance | 272 | `market.matching.pool-size` | `market.matching.order-state-pool-size` |

### Compounding detail within java-conventions.md

The inconsistency occurs **within the same paragraph**:

```
Line 289: | `OrderState` instances | `ObjectPool<OrderState>` sized by
          `market.matching.pool-size` |
                ↑ WRONG

Line 291: ...The pool is sized via `market.matching.order-state-pool-size`
          as documented in Feature 001 Rule 11.
                ↑ CORRECT (same pool, same paragraph)
```

A developer reading this table sees two different config keys applied to what
the text itself states is the same pool. This is maximally confusing: the same
structure in the same section is referenced by two different names.

### All correct usages (7 documents)

- `java-conventions.md` §2 class inventory, `OrderStatePool` row: ✓ `market.matching.order-state-pool-size`
- `java-conventions.md` §A.3, `StopList entries` row: ✓ `market.matching.order-state-pool-size`
- `java-conventions.md` §A.3, footprint formula text: ✓ abbreviated as `order-state-pool-size` (within context)
- `market-matching.md`: ✓ `market.matching.order-state-pool-size`
- Feature 001: ✓ `market.matching.order-state-pool-size` (Rule 11)
- Feature 002, 007, 009, 023, 024: ✓ `market.matching.order-state-pool-size`

### Conclusion

The fix is two targeted substitutions. No design decision is required; the
correct key is already unambiguous from seven consistent usages.

---

## 3. Deep Explanation of the Issue

### 3.1 What the Pool Is

`OrderStatePool` is a fixed-size, array-backed object pool that pre-allocates
`OrderState` instances at startup. It is the central allocation mechanism for
the order matching hot path (Constitution NFR N-03: zero heap allocation on
the critical path). Every resting order in the CLOB and every resting stop
order occupies one slot in this pool. The pool size must be ≥ the maximum
number of simultaneously resting orders the system must support.

Pool exhaustion policy (per java-conventions.md §A.3):
- **REJECT** (default): new order is rejected with `OrdRejReason=0`,
  `Text="Order pool exhausted"`.
- **THROW**: `PoolExhaustedException` thrown, propagating to the caller.
- **ALLOCATE** (heap fallback): explicitly prohibited — violates N-03 and
  silently degrades GC pause behaviour.

Getting the pool size wrong has direct operational consequences:
- **Undersized pool** (read from missing key, default=0 or some small default):
  orders are rejected at low load with `"Order pool exhausted"` messages that
  appear to be bugs or capacity shortfalls. Operators have no visibility into
  the root cause without inspecting config loading logs.
- **No error at startup**: pool sizing errors are not detected until the pool is
  first exhausted under live traffic.

### 3.2 Why Two Names Exist

The key `market.matching.pool-size` is the original name from early design
iterations. When `OrderEntryPool` (for `OrderEntry` objects in the book) was
added alongside `OrderStatePool`, the pool-size key became ambiguous — it could
refer to either pool. The key was renamed to `market.matching.order-state-pool-size`
to make the referent explicit. All module and feature design documents were
updated, but two reference documents (`java-conventions.md` and
`build-and-test.md`) retained the old name in isolated locations.

### 3.3 Silent Failure Mode

Spring Boot `@ConfigurationProperties` binding silently skips unknown keys.
If `MarketProperties` binds `matching.orderStatePoolSize` from
`market.matching.order-state-pool-size` and a developer names the JVM argument
`-Dmarket.matching.pool-size=50000`, the property reads 0 (or whatever the Java
field default is). There is no startup warning, no exception, no indication
that the intended value was not applied. The pool initialises at size 0 or the
field default, and orders begin failing under minimal load.

The reverse is equally silent: a developer who discovers `market.matching.pool-size`
in `build-and-test.md` or the allocation contract sets that key, believes the
pool is configured, and ships to production with an unconfigured pool.

---

## 4. How Similar Systems Handle This

### Spring Boot Config Key Naming (Industry Baseline)

Spring Boot's own style guide (and the Actuator `/configprops` convention)
recommends kebab-case, hierarchical keys that include the owning subsystem
at every level. For example: `spring.datasource.hikari.maximum-pool-size`
rather than `spring.datasource.pool-size`. The Hikari-specific key prevents
confusion with other connection pools (Tomcat DBCP, BoneCP). This is precisely
the pattern applied when `order-state-pool-size` was added to disambiguate from
a hypothetical `order-entry-pool-size` or `rfq-pool-size`.

### 12-Factor App Config Principle

The 12-Factor methodology's Config rule (III) requires that all config values be
injectable from the environment and be unambiguously named. When two names exist
for the same config value, deployments are fragile and environment-specific
overrides (`-D` flags, Kubernetes ConfigMaps, etc.) may silently not apply.

### Production Trading System Practice (CME/Eurex/LSE)

Low-latency trading systems universally apply the following discipline for pool
sizing config:

1. **One key per pool, no abbreviation**: Each pool has a globally unique,
   fully qualified config key. `matching.order-state-pool-size` and
   `matching.order-entry-pool-size` are different keys for different pools.
   No umbrella `pool-size` key exists.

2. **Startup validation of pool sizes**: At startup, a validator confirms that
   all pool sizes are explicitly configured (not defaulting) and that
   `order-state-pool-size ≥ max-active-orders-per-instrument ×
   max-instruments`. CME's matching engine startup check aborts the process
   if pool sizes are zero or below a minimum threshold.

3. **Config documentation co-located with implementation**: Pool size config
   is documented in the module that owns the pool — not in separate reference
   documents that can drift. The reference document links to the module design
   rather than restating the key.

### Agrona ObjectPool / Chronicle Queue Config Conventions

Agrona's own examples (in their GitHub documentation and the Aeron codebase,
which uses Agrona structures) follow the same pattern: buffer pools are
configured with explicit keys like `aeron.term.buffer.length` and
`aeron.ipc.term.buffer.length` — never a generic `aeron.buffer.size`.

### Key Lesson

The shorter key name (`pool-size`) was a premature abbreviation that survived
in two documents after the full rename. Production systems treat pool sizing
config keys as non-negotiable: they are explicit, unique per pool, and validated
at startup. The rename was the right decision; the fix is completing it.

---

## 5. Recommended Fix

Two substitutions. No design decision required.

### Fix 1: java-conventions.md §A.3 matching thread pre-allocation table

**Current (line 289):**
```
| `OrderState` instances | `ObjectPool<OrderState>` sized by `market.matching.pool-size` |
```

**Corrected:**
```
| `OrderState` instances | `ObjectPool<OrderState>` sized by `market.matching.order-state-pool-size` |
```

This eliminates the intra-paragraph contradiction (line 289 says `pool-size`,
line 291 says `order-state-pool-size` for the same pool).

### Fix 2: build-and-test.md §6 heap sizing guidance

**Current (line 272):**
```
**Heap sizing guidance:** Size the heap to hold the pre-allocated pools
(`market.matching.pool-size` × `OrderState` footprint + ...)
```

**Corrected:**
```
**Heap sizing guidance:** Size the heap to hold the pre-allocated pools
(`market.matching.order-state-pool-size` × `OrderState` footprint + ...)
```

### No Other Changes Needed

- All module designs already use `order-state-pool-size` — no changes.
- All feature designs already use `order-state-pool-size` — no changes.
- `java-conventions.md` class inventory (`OrderStatePool` row) already correct — no change.
- `java-conventions.md` `StopList entries` row already correct — no change.
- `java-conventions.md` footprint formula text uses abbreviated `order-state-pool-size` in context — acceptable shorthand; no change needed.

---

## 6. Impact Assessment

| Scope | Change | Risk |
|-------|--------|------|
| `java-conventions.md` | Replace `pool-size` with `order-state-pool-size` in one table cell | Zero runtime impact; documentation only |
| `build-and-test.md` | Replace `pool-size` with `order-state-pool-size` in one sentence | Zero runtime impact; documentation only |
| Module/feature designs | No change | — |
| Runtime behaviour | No change (no code exists yet) | — |

Both fixes are single-token substitutions in documentation files.

---

## 7. Summary

CM-31 is caused by two stranded references to the old config key name
`market.matching.pool-size` that were not updated when the key was renamed to
`market.matching.order-state-pool-size`. The correct key is unambiguous —
seven documents use it consistently. The fix is two targeted substitutions:

1. `java-conventions.md` §A.3, `OrderState instances` row: `pool-size` → `order-state-pool-size`
2. `build-and-test.md` §6 heap sizing guidance: `pool-size` → `order-state-pool-size`

Both are low-risk, mechanical changes that eliminate a silent misconfiguration
risk at implementation time.
