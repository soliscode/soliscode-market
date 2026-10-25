# Agent: Java Design Synthesis

## Purpose

Cross-check all generated Java design documents for internal consistency, completeness, and alignment with the language-agnostic design. Identify gaps, contradictions, missing module designs, and features without implementation plans. Produce a prioritized action list.

## Documents to Read

### All Generated Java Designs
1. All files in `docs/tech-design/modules/` — per-module Java designs
2. `docs/tech-design/concurrency.md` — cross-cutting threading, memory, and allocation design
3. `docs/tech-design/serialization.md` — cross-cutting SBE schema, codec, buffer, and wire format design
4. All files in `docs/tech-design/features/` — per-feature Java implementation designs
4. `docs/tech-design/synthesis.md` — previous synthesis (if exists), to track resolution of prior issues

### Java Reference
4. `docs/tech-design/reference/java-conventions.md` — class inventory (authoritative source for class names)
5. `docs/tech-design/reference/build-and-test.md` — module dependency graph
6. `docs/tech-design/reference/framework-patterns.md` — established patterns

### Language-Agnostic Design (for alignment checks)
7. `docs/system-design/system/architecture.md` — threading model, data flows
8. `docs/system-design/system/domain-model.md` — domain concepts
9. `docs/system-design/system/api-contracts.md` — wire format
10. `docs/system-design/components/` — all component `_index.md` files (to check coverage)
11. `docs/system-design/features/` — all feature `_index.md` files (to check coverage)

## Synthesis Checklist

### 1. Coverage Completeness
- [ ] Every component in `docs/system-design/components/` has a corresponding module design in `docs/tech-design/modules/`
- [ ] Every feature with status "design-complete" or later in `docs/system-design/features/` has a corresponding feature design in `docs/tech-design/features/`
- [ ] Every class listed in `java-conventions.md` §2 appears in at least one module design
- [ ] Every acceptance criterion across all features is mapped to at least one test (if test designs exist)

### 2. Cross-Module Consistency
- [ ] Class names in module designs match `java-conventions.md`
- [ ] Constructor dependencies in module designs are satisfiable — every dependency type is defined in an upstream module
- [ ] Module dependency directions in designs match the dependency graph in `build-and-test.md`
- [ ] No circular dependencies introduced
- [ ] Interface contracts referenced across modules have consistent method signatures
- [ ] Config keys are unique — no two modules claim the same config key with different semantics

### 3. Cross-Feature Consistency
- [ ] Features that modify the same class describe compatible changes
- [ ] SBE wire format changes across features don't conflict (field IDs, enum values)
- [ ] Shared state (e.g., `OrderContextStore`, `OrderManager`) changes are compatible across features
- [ ] Feature dependencies are acyclic and explicitly declared

### 4. Design-to-Reference Alignment
- [ ] Thread safety annotations match the threading model in `architecture.md`
- [ ] Allocation-free claims on the hot path are consistent with data structure choices
- [ ] Configuration keys match the config schema in `architecture.md`
- [ ] Data flow traces in feature designs match the data flow descriptions in `architecture.md`

### 5. Completeness of Individual Designs
- [ ] Every module design has: package structure, class inventory, interface contracts, configuration, metrics, dependencies
- [ ] Every feature design has: affected modules, data flow, AC mapping, error handling
- [ ] No "TBD" or placeholder sections remain in any design

## Output Format

```markdown
# Java Design Synthesis

> Generated: {date}
> Module designs reviewed: {count} / {total components}
> Feature designs reviewed: {count} / {total design-complete features}

## Overall Status: COMPLETE | GAPS REMAINING | BLOCKED

## Coverage Summary

### Module Coverage
| Component | Module Design | Status |
|-----------|--------------|--------|
| {component} | {file or MISSING} | {complete/partial/missing} |

### Feature Coverage
| Feature | Feature Design | Status |
|---------|---------------|--------|
| {NNN — name} | {file or MISSING} | {complete/partial/missing} |

## Cross-Module Issues

### {Issue Title}
- **Modules:** {affected modules}
- **Problem:** {description}
- **Recommended fix:** {action}

## Cross-Feature Issues

### {Issue Title}
- **Features:** {affected features}
- **Problem:** {description}
- **Recommended fix:** {action}

## Alignment Issues

### {Issue Title}
- **Design doc:** {file}
- **Reference doc:** {file}
- **Problem:** {description}
- **Recommended fix:** {action}

## Missing Designs (Priority Order)

| Priority | Type | Name | Reason |
|----------|------|------|--------|
| 1 | module/feature | {name} | {why it should be designed next} |

## Action List

### Tier 1 — Must Fix Before Implementation
{numbered list}

### Tier 2 — Fix Before Feature Complete
{numbered list}

### Tier 3 — Documentation Improvements
{numbered list}
```
