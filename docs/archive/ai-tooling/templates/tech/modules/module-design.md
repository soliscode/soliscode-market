# Module: {module-name} — Design

> Implementation design for the {module-name} module.

---

## 1. Responsibility

{What this module does and where it sits in the module graph.}

## 2. Public API

### Classes / Interfaces

| Type | Name | Description |
|------|------|-------------|
| Interface | {InterfaceName} | {Contract it defines} |
| Class | {ClassName} | {What it implements} |

### Key Methods

| Class | Method | Description |
|-------|--------|-------------|
| {Class} | `{method(params)}` | {What it does, pre/post conditions} |

## 3. Internal Structure

<!-- Package layout and key internal classes. -->

| Package | Contents |
|---------|----------|
| {package} | {What lives here} |

## 4. Dependencies

| Dependency | Type | Why |
|-----------|------|-----|
| {module or library} | Compile / Runtime / Test | {Justification} |

## 5. Configuration

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| {property} | {type} | {default} | {what it controls} |

## 6. Threading Model

<!-- How this module interacts with threads: single-threaded, thread-per-X, thread-safe, etc. -->

{Description of threading expectations and guarantees.}

## 7. Allocation Profile

<!-- For performance-critical modules: what allocates and what doesn't. -->

| Operation | Allocates? | Notes |
|-----------|-----------|-------|
| {operation} | Yes/No | {Details} |
