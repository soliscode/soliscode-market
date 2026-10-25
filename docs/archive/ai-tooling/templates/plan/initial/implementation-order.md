# {Project Name} — Implementation Order

> Module and feature build sequence for initial implementation.

---

## 1. Module Build Order

<!-- Order in which modules should be created. Earlier modules must compile before later ones can begin. -->

| Phase | Module | Depends On | Deliverable |
|-------|--------|-----------|-------------|
| 1 | {e.g., module-api} | (none) | {e.g., Shared interfaces and domain types} |
| 2 | {e.g., module-core} | module-api | {e.g., Core logic compiles against API} |
| 3 | {e.g., module-app} | module-api, module-core | {e.g., Application assembles and starts} |

## 2. Feature Build Order

<!-- Order in which features should be implemented. Respects both module dependencies and feature dependencies. -->

| Phase | Feature | Prerequisites | Modules Affected | Rationale |
|-------|---------|--------------|-----------------|-----------|
| 1 | [{NNN — Name}]({path}) | (none) | {modules} | {Why this goes first} |
| 2 | [{NNN — Name}]({path}) | Feature {NNN} | {modules} | {Why this order} |

## 3. Bootstrap Tasks

<!-- Work that must be done before any feature implementation begins: project skeleton, build setup, shared infrastructure. -->

- [ ] **B-1:** {e.g., Create multi-module project skeleton with build configuration}
- [ ] **B-2:** {e.g., Set up code generation pipeline}
- [ ] **B-3:** {e.g., Create shared test infrastructure}

## 4. Integration Milestones

<!-- Points where independently built modules are integrated and verified together. -->

| Milestone | After Features | Verification |
|-----------|---------------|-------------|
| {e.g., M-1: End-to-end smoke test} | {feature list} | {What is tested} |

## 5. Constraints

- {e.g., Module X must be fully tested before module Y begins}
- {e.g., Feature A and B can be developed in parallel}
