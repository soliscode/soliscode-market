# T-0122 — Phase 1 cleanup: retire dead QFJ MD code

**Goal:** delete anything in `market-marketdata` that became unreachable under T-0121. Cleanup task; no behavior change.

**Closure gate:** zero `quickfix.*` references in `market-marketdata/src/main`; all 18 modules build green; full reactor + perf-IT triad green.

## Files to delete

Candidates depend on T-0121's exact diff. Likely:
- Any remaining `MdFixWriter`-shaped helpers that wrapped QFJ-specific concerns.
- Test fixtures that constructed `quickfix.fix44.*` message objects directly.

## Files to edit

| Path | Change |
|---|---|
| `docs/tech-design/reference/dependency-management.md` | Mark QFJ as session-layer-only (until T-0124 drops it entirely) |

## Acceptance checklist

- [ ] No `quickfix.*` references in `market-marketdata/src/main`.
- [ ] No unreachable code on the MD path (verified via IDE inspector or `mvn dependency:analyze`).
- [ ] All 18 modules build green; full reactor + perf-IT triad green.
- [ ] `mvn test` green.

## Out of scope

- Removing the QFJ dependency from the project's `pom.xml`. That's T-0124, after T-0123 closes.
