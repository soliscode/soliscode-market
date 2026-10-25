# {Component Name} — Overview

> Responsibilities, boundaries, and interfaces for {component name}.

---

## 1. Responsibility

{One or two sentences: what this component does and why it exists.}

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| {Interface name} | {What it exposes and to whom} |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| {Interface name} | {Component} | {What it uses and why} |

## 3. Boundaries

- **Owns:** {Data, state, or concerns this component is authoritative over}
- **Does not own:** {Explicitly excluded responsibilities}

## 4. Internal Structure

<!-- Optional: sub-components, internal layers, or key abstractions within this component. -->

```mermaid
graph TD
    subgraph "{Component Name}"
        sub1["Sub-component 1"]
        sub2["Sub-component 2"]
        sub1 --> sub2
    end
```

## 5. Key Invariants

- {Invariant 1: rule that must always hold within this component}

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| {Component or module} | Compile / Runtime | {Why needed} |
