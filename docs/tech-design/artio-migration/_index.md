# Artio migration — tech design

Per-task file-level commit lists for the QFJ → Artio migration. The decision rationale lives in [ADR 032](../../system-design/system/decisions/032-artio-migration.md); the operational + topology view lives in [`docs/system-design/system/artio-migration.md`](../../system-design/system/artio-migration.md).

## Index

| File | Task | What it covers |
|---|---|---|
| [phase-1-infrastructure.md](phase-1-infrastructure.md) | T-0120 | Aeron Media Driver + Artio engine scaffolding |
| [phase-1-marketdata.md](phase-1-marketdata.md) | T-0121 | Market-data layer migration + perf validation |
| [phase-1-cleanup.md](phase-1-cleanup.md) | T-0122 | Retire dead QFJ MD code |
| [phase-2-session.md](phase-2-session.md) | T-0123 | OE + Admin + DropCopy migration + HA-topology smoke test (umbrella) |
| [test-support-coexistence.md](test-support-coexistence.md) | T-0127 | Artio TestKit ↔ `FixTestClient` mapping + stop-and-report decision |
| [session-coexistence-shim.md](session-coexistence-shim.md) | T-0127 | QFJ↔Artio source-level coexistence strategy for T-0128 → T-0129 |
| [phase-2-dependency-drop.md](phase-2-dependency-drop.md) | T-0124 | Drop QFJ from `pom.xml`; ADR 024 formally retired |
| [test-plan.md](test-plan.md) | All phases | Parity tests, perf-IT acceptance bars, regression-chase strategy |
| [external-plugin-migration-note.md](external-plugin-migration-note.md) | T-0124 | Guidance for external `MdFixFormatPlugin` authors |
| [observability.md](observability.md) | T-0120 → T-0124 | Metric naming, log streams, dashboard transitions |

## Working invariants

These hold across all phases; deviation triggers stop-and-report:

- **No new QFJ code.** Once T-0120 lands, any new `quickfix.*` import in `market-marketdata` (or, after T-0123, anywhere) is a regression. Code reviews check for this.
- **No abstraction-layer SPI between QFJ and Artio.** ADR 024 §"Why big-bang, not gradual" — a `FixEngine` shim defeats the migration's value.
- **Field-level parity, not byte parity.** Same fields, same values, FIX-compliant ordering. Outbound differences within FIX-compliant emit rules are acceptable.
- **Allocation-free hot paths preserved.** `HotPathAllocationProfilingIT` must stay green through every phase. Artio is allocation-free by design; the migration cannot regress what we have.
- **Existing test corpus is the migration's regression net.** All unit tests, system tests, and perf-ITs that pass before each phase must pass after that phase, modulo wire-byte-parity tests being explicitly retired.

## Estimated effort (refresh of ADR 024 §"Realistic migration cost")

| Task | Estimate (sessions) |
|---|---|
| T-0119 (this design package) | ~1 |
| T-0120 (infra scaffolding) | ~2–3 |
| T-0121 (MD migration + perf) | ~4–6 |
| T-0122 (MD cleanup) | ~1 |
| T-0123 (session + HA topology — umbrella, decomposed 2026-05-22) | ~12–16 |
| ↳ T-0127 (TestKit spike + coexistence design) | ~1–2 |
| ↳ T-0128 (translator + builders + SecurityStatus) | ~2–3 |
| ↳ T-0129 (acceptors + RFQ + FixTestClient + 84 system tests) | ~6–8 |
| ↳ T-0130 (HA-topology warm-standby + sub-second RTO) | ~2–3 |
| ↳ T-0131 (final perf gate + zero-QFJ scan + ADR sunset) | ~1–2 |
| T-0124 (drop QFJ + final cleanup) | ~1 |
| **Total** | **~21–28 sessions** |
