# {Project Name} — Interface Catalog

> Cross-module contracts. The single source of truth for interfaces shared between modules. Code generation agents use this to ensure independently built modules integrate correctly.

---

## 1. Interface Summary

| Interface | Providing Module | Consuming Module(s) | Description |
|-----------|-----------------|---------------------|-------------|
| {InterfaceName} | {module} | {module(s)} | {One-line purpose} |

## 2. Interface Definitions

### {InterfaceName}

| Attribute | Value |
|-----------|-------|
| **Providing module** | {module} |
| **Consuming module(s)** | {module(s)} |
| **Package** | {full package path} |
| **Threading** | {e.g., "Called on caller's thread" / "Must be called from matching thread"} |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `{methodName}` | `{paramType paramName, ...}` | `{returnType}` | `{exceptionType(s) or none}` | {What it does, pre/post conditions} |

#### Contract Rules

- {e.g., "Must not block for more than N microseconds"}
- {e.g., "Caller must not hold references to returned objects beyond the current processing cycle"}
- {e.g., "Implementations must be thread-safe" / "Not thread-safe — single-thread access only"}

### {InterfaceName}

| Attribute | Value |
|-----------|-------|
| **Providing module** | {module} |
| **Consuming module(s)** | {module(s)} |
| **Package** | {full package path} |
| **Threading** | {threading expectation} |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `{methodName}` | `{params}` | `{returnType}` | `{exceptions}` | {description} |

#### Contract Rules

- {rule}

## 3. Callback / Listener Interfaces

<!-- Interfaces where the consuming module provides the implementation and the providing module invokes it. -->

### {ListenerName}

| Attribute | Value |
|-----------|-------|
| **Defined in** | {module} |
| **Implemented by** | {module(s)} |
| **Invoked by** | {module} |
| **Threading** | {e.g., "Called on the matching thread — must not block"} |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| `{onEvent}` | `{params}` | `{returnType}` | {What it signals} |

## 4. Shared Data Types

<!-- Types passed across module boundaries — DTOs, enums, value objects. -->

| Type | Kind | Defined In | Used By | Description |
|------|------|-----------|---------|-------------|
| {TypeName} | {enum / record / value object} | {module} | {module(s)} | {Purpose} |

## 5. Dependency Matrix

<!-- Which module depends on which interfaces. -->

| Module | Provides | Consumes |
|--------|----------|----------|
| {module} | {interface list} | {interface list} |
