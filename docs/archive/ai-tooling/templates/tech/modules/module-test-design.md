# Module: {module-name} — Test Design

> Test strategy for the {module-name} module.

---

## 1. Test Categories

| Category | Scope | Framework | Count (est.) |
|----------|-------|-----------|-------------|
| Unit | {What is tested in isolation} | {e.g., JUnit 5} | {Estimate} |
| Integration | {What is tested together} | {e.g., JUnit 5 + Spring Test} | {Estimate} |
| Property-based | {Invariants tested generatively} | {e.g., jqwik} | {Estimate} |

## 2. Key Test Scenarios

### {Scenario Group}

| Test | Description | Type |
|------|-------------|------|
| {testMethodName} | {What it verifies} | Unit / Integration |

## 3. Test Fixtures and Helpers

| Fixture | Purpose |
|---------|---------|
| {FixtureName} | {What it sets up} |

## 4. Mocking Strategy

| Dependency | Mock / Stub / Real | Rationale |
|-----------|-------------------|-----------|
| {Dependency} | {Approach} | {Why} |

## 5. Performance Tests

<!-- If applicable: benchmarks, allocation tests, latency tests. -->

| Test | Metric | Target | Tool |
|------|--------|--------|------|
| {test name} | {e.g., p99 latency} | {threshold} | {e.g., JMH} |
