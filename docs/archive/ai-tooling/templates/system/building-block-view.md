# {Project Name} — Building Block View

> Static decomposition: layers, modules, and boundaries.

---

## 1. Top-Level Decomposition

<!-- C4 Level 2: container diagram or equivalent showing major building blocks. -->

```mermaid
graph TD
    block1["Block 1\nResponsibility summary"]
    block2["Block 2\nResponsibility summary"]
    block1 -->|"interface"| block2
```

## 2. Building Blocks

### {Block Name}

| Attribute | Value |
|-----------|-------|
| **Responsibility** | {What this block does} |
| **Interfaces provided** | {What it exposes} |
| **Interfaces consumed** | {What it depends on} |
| **Isolation rule** | {Compile-time dependency constraints} |

### {Block Name}

| Attribute | Value |
|-----------|-------|
| **Responsibility** | {What this block does} |
| **Interfaces provided** | {What it exposes} |
| **Interfaces consumed** | {What it depends on} |
| **Isolation rule** | {Compile-time dependency constraints} |

## 3. Dependency Rules

<!-- Which blocks may depend on which. State what is forbidden as well as what is allowed. -->

- {Block A} depends only on {Block B} — never on {Block C}
- All injection and wiring happens in {Block X}

## 4. Cross-Cutting Concerns

| Concern | Handling Strategy |
|---------|------------------|
| {e.g., Logging} | {e.g., Dedicated off-path consumer} |
| {e.g., Configuration} | {e.g., Single config file, injected at startup} |
