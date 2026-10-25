# Feature {NNN} — {Feature Name}: Test Design

> Test strategy for this feature across all affected modules.
> Reference: [implementation.md](implementation.md)

---

## 1. Test Scope

| Module | Test Type | Focus |
|--------|-----------|-------|
| {module} | Unit | {What is tested} |
| {module} | Integration | {What is tested end-to-end} |

## 2. Test Scenarios

### {Scenario Group — e.g., Happy Path}

| Test | Module | Type | Description |
|------|--------|------|-------------|
| {testName} | {module} | Unit | {What it verifies} |

### {Scenario Group — e.g., Edge Cases}

| Test | Module | Type | Description |
|------|--------|------|-------------|
| {testName} | {module} | Unit | {What it verifies} |

### {Scenario Group — e.g., Error Paths}

| Test | Module | Type | Description |
|------|--------|------|-------------|
| {testName} | {module} | Integration | {What it verifies} |

## 3. Test Fixtures

| Fixture | Purpose | Shared? |
|---------|---------|---------|
| {FixtureName} | {What it provides} | {Yes — where / No} |

## 4. Acceptance Test Mapping

<!-- Map back to acceptance criteria from requirements.md. -->

| Acceptance Criterion | Test(s) | Status |
|---------------------|---------|--------|
| AC-1 | {test names} | {Pending / Written / Passing} |
| AC-2 | {test names} | {Pending / Written / Passing} |
