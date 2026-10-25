# {Project Name} — Test Infrastructure

> Shared test utilities, fixtures, base classes, and conventions across modules.

---

## 1. Test Module Organization

<!-- Where shared test code lives in the module structure. -->

| Module | Contents | Consumers |
|--------|----------|-----------|
| {e.g., module-api (test scope)} | {e.g., Builders, test domain objects} | {All modules} |
| {e.g., module-test-support} | {e.g., Shared fixtures, base classes, harnesses} | {All modules} |

## 2. Base Test Classes

| Class | Purpose | Module |
|-------|---------|--------|
| {e.g., AbstractMatchingTest} | {e.g., Sets up order book, provides assertion helpers} | {module} |

## 3. Builders and Factories

<!-- Test data builders for domain objects. -->

| Builder | Builds | Default State | Module |
|---------|--------|--------------|--------|
| {e.g., OrderBuilder} | {e.g., Order} | {e.g., BUY 100 @ 10.00, DAY} | {module} |
| {e.g., MessageBuilder} | {e.g., Encoded message buffer} | {e.g., Valid NewOrderSingle} | {module} |

## 4. Mock / Stub Implementations

| Interface | Test Implementation | Behavior | Module |
|-----------|-------------------|----------|--------|
| {e.g., Transport} | {e.g., RecordingTransport} | {e.g., Captures all sent messages for assertion} | {module} |
| {e.g., Clock} | {e.g., FixedClock} | {e.g., Returns a controllable timestamp} | {module} |

## 5. Test Configuration

| Profile / Config | Purpose | Differs From Production |
|-----------------|---------|------------------------|
| {e.g., test profile} | {e.g., In-memory stores, fast timeouts} | {Key differences} |

## 6. Assertion Helpers

| Helper | Purpose | Module |
|--------|---------|--------|
| {e.g., OrderBookAssert} | {e.g., Fluent assertions on order book state} | {module} |

## 7. Conventions

- {e.g., Every test class ends with `Test` suffix}
- {e.g., Integration tests use `@Tag("integration")`}
- {e.g., No test may depend on execution order}
- {e.g., Tests must not sleep — use controllable clocks and latches}
