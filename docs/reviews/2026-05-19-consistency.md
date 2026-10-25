# Design Review: Consistency — 2026-05-19

> Reviewer: docs/archive/ai-tooling/agents/system-review/consistency-checker.md
> Focus: F-038 cut-over (`docs/system-design/features/038-fix-market-data-plugins/cutover.md`)

## Review Status: APPROVED WITH CONDITIONS

---

### Conditions

**C-1 (HIGH) — Three cutover-specific property names not yet in `MdFixProperties.java`**

`cutover.md` references three runtime configuration properties that are not defined in the shipped `MdFixProperties` record:

- `market.md-fix.migration.f026-compat-default` (referenced in cutover.md §2, §3, §5.5, and §7.3)
- `market.md-fix.parity-probe.enabled` (referenced in cutover.md §4.1, §4.4, §5.1–§5.4, §7.1)
- `market.md-fix.migration.f026-compat-default` is also referenced in requirements.md Rule MIG-4 / MIG-5, and design.md §7.4

The live `MdFixProperties.java` record has `dialects`, `defaultDialect`, `enabled`, `pluginDegraded`, `frameQueue`, `adminPipeline`, and `plugins` — but no `migration` sub-record and no `parityProbe` field. The configuration comment at line 152 of `MdFixConfiguration.java` refers to `market.md-fix.migration.*` as if it exists, but no corresponding record field is wired. **The compat-default flag is load-bearing for MIG-4, the rollback path in design.md §7.4, and all five stages of the rollout playbook; the parity-probe flag controls sub-scope B.** Sub-scope C cannot be implemented without these properties, and any integration test that exercises the rollback drill will fail.

Resolution required before sub-scope B/C begin: add `Migration` and `ParityProbe` nested records to `MdFixProperties`, or confirm T-0106 wired them under different field names and correct the documentation.

**C-2 (MEDIUM) — Six cutover-specific metric names are doc-only; none exist in `MdFixMetrics.java`**

`cutover.md §6` introduces six metrics:

| Metric | Status |
|---|---|
| `md.fix.parity.observations` | Doc-only — absent from `MdFixMetrics.java` |
| `md.fix.parity.divergence` | Doc-only — absent |
| `md.fix.dispatcher.encode.duration` | Doc-only — absent |
| `md.fix.dispatcher.events.total` | Doc-only — absent |
| `md.fix.resolver.logons` | Doc-only — absent |
| `md.fix.subsystem.enabled` | Doc-only — absent |

The existing `MdFixMetrics.java` only defines `md.fix.plugin.errors.total`, `md.fix.plugin.degraded.total`, `md.fix.plugin.missed-frames.total`, and `md.fix.subscriptions.active`. The six new metrics are sub-scope B deliverables, so this is expected to be doc-ahead-of-code. The condition is that sub-scope B's implementation plan must register these in `MdFixMetrics` (or a sibling `MdFixParityMetrics` class) — the names in cutover.md §6 should be treated as the authoritative contract for that implementation.

**C-3 (LOW) — `md-fix-parity` actuator endpoint is a novel surface not cross-referenced in design.md or requirements.md**

cutover.md §4.3 defines `/actuator/md-fix-parity` with a JSON shape. design.md and requirements.md describe `md.fix.plugins` (OBS-3) and `md.fix.sessions` (OBS-7) actuator surfaces, but `/actuator/md-fix-parity` appears only in cutover.md. The endpoint will need a Spring `InfoContributor` or `Endpoint` class in `market-app`. Sub-scope B should add a cross-reference from this document back to the actuator surface in requirements.md (as a new OBS-8 rule or an explicit note), to ensure it is not silently dropped as "not in the design."

---

### Detail Sections

#### Rule IDs cited in cutover.md — verification

| Rule cited | Exists in requirements.md | Notes |
|---|---|---|
| MIG-2 | Yes — §MIG Rule MIG-2 | Correctly cited; fields listed in cutover.md §4.2 match design.md §7.3 and requirements.md MIG-2. |
| MIG-3 | Yes — requirements.md Rule MIG-3 | Correctly cited in cutover.md §3 (session behaviour). |
| MIG-4 | Yes — requirements.md Rule MIG-4 | Correctly cited for compat-default flag semantics. |
| MIG-5 | Yes — requirements.md Rule MIG-5 | Correctly cited. cutover.md §7.3 references MIG-5 preconditions for encoder removal. |
| DIA-2 | Yes — requirements.md Rule DIA-2 | Correctly cited; reject reason `INVALID_DIALECT_CONFIG` matches. |
| DIA-3 | Yes — requirements.md Rule DIA-3 | Correctly cited; `DIALECT_NOT_LOADED` reject matches. |
| DIA-4 | Not cited by name | cutover.md §3 row 2 references it indirectly — slightly imprecise wording. |
| DIA-5 | Yes — requirements.md Rule DIA-5 | Not explicitly cited; correctly omitted (cutover is 4.4-only). |
| FMP-4 | Yes — requirements.md Rule FMP-4 | Correctly cited in §1 (per-session vs per-instrument routing being settled). |
| SUB-6 | Yes — requirements.md Rule SUB-6 | Referenced in cutover.md §5.3 drill step 4 (`RptSeq` continuity). |

All cited rules exist. No broken rule references found.

#### Property name consistency

| Property | cutover.md | requirements.md | design.md | `MdFixProperties.java` |
|---|---|---|---|---|
| `market.md-fix.enabled` | ✓ used throughout | ✓ in Configuration table | ✓ §7.4 step 2 | ✓ `enabled` field |
| `market.md-fix.migration.f026-compat-default` | ✓ used throughout | ✓ in Configuration table | ✓ §7.4 | **ABSENT** |
| `market.md-fix.parity-probe.enabled` | ✓ defined in §4.1 | Not in Configuration table (sub-scope B deliverable) | Not mentioned | **ABSENT** |
| `market.md-fix.sessions.<senderCompId>.format-id` | Not cited directly | ✓ in Configuration table | ✓ DIA-1 | Implemented as `market.md-fix.dialects.<senderCompId>` — **name mismatch** |

The last row is a potential inconsistency: requirements.md Configuration table uses `market.md-fix.sessions.<senderCompId>.format-id`, but the shipped `MdFixProperties.java` uses `market.md-fix.dialects.<senderCompId>`. cutover.md uses "per-session `format-id` mappings" without spelling out the key, so it does not hard-code either name. This discrepancy should be resolved before sub-scope C adds tests.

#### Component / class name verification

All 8 class names cited in cutover.md verified against codebase: `SessionDialectResolver`, `MdFixEventDispatcher`, `MdFixPluginRegistry`, `MarketDataFIXAcceptor`, `DeltaEncoder`, `SnapshotEncoder`, `Fix44StandardPluginWireParityTest`, `DepthCacheEntry`, `SafePluginProxy`. All exist in their stated modules. No broken class name references.

#### Metric naming consistency

The six metrics introduced by cutover.md §6 follow the `md.fix.*` subsystem prefix established by F-038 (documented in requirements.md OBS-1). They are consistent with the F-010 `.total` suffix convention on counters. The naming is internally consistent within cutover.md. The only gap is that these names are not yet in `MdFixMetrics.java` (sub-scope B), which is expected for a design-ahead-of-implementation document.

#### T-0108 BOARD.md vs cutover.md sub-scope alignment

The BOARD.md T-0108 block lists six sub-scopes A–F. cutover.md §5 maps stages as Stage 0–3 + Stage 1.5 rollback drill. cutover.md §7.3 mentions "Sub-scope F (F-026 encoder removal)" and "Sub-scope B implementation." These references are consistent with the BOARD.md lettering. No mismatch found.

#### "F-037 Phase 2" naming correction

BOARD.md reconcile note (2026-05-19, seventh pass) states: "T-0099 closed (F-037 Phase 2 complete); F-037 and F-038 are parallel features, not phases of the same migration." cutover.md T-0108 block's **Naming note** is internally consistent. cutover.md itself does not claim to be "Phase 2" and does not confuse F-037 Phase 2 (T-0099) with this task. The naming is correct throughout.

### Counts Verified

- Rule IDs cited: 8 verified (MIG-2, MIG-3, MIG-4, MIG-5, DIA-2, DIA-3, FMP-4, SUB-6); all exist in requirements.md or design.md.
- Class names cited: 8 verified against codebase; all present.
- Sub-scope letters (A–F): match between cutover.md and BOARD.md T-0108.
- Metrics introduced: 6 in cutover.md §6; 0 of 6 in `MdFixMetrics.java` (expected — sub-scope B deliverables).
- Existing metrics in `MdFixMetrics.java`: 4; all consistent with requirements.md OBS-1.

### Stale Index Files

- `/docs/system-design/features/038-fix-market-data-plugins/_index.md` does not list `cutover.md`. Should be added: `[cutover.md](cutover.md) — Operational rollout playbook for Phase 1 cut-over; live-load wire-parity probe; subscription handoff; staging/production sequencing. Owned by T-0108.`
