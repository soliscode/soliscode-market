# {Project Name} — Domain Model

> Core domain concepts, entities, aggregates, state machines, and ubiquitous language.

---

## 1. Core Entities

### {Entity Name}

| Field | Type | Description |
|-------|------|-------------|
| {field} | {type} | {purpose} |

### {Entity Name}

| Field | Type | Description |
|-------|------|-------------|
| {field} | {type} | {purpose} |

## 2. Aggregates and Boundaries

<!-- Which entities form aggregates? What are the consistency boundaries? -->

| Aggregate | Root Entity | Contains | Invariants |
|-----------|-------------|----------|------------|
| {Aggregate} | {Root} | {Child entities} | {Rules that must hold} |

## 3. State Machines

### {Entity} Lifecycle

```mermaid
stateDiagram-v2
    [*] --> State1
    State1 --> State2: event
    State2 --> [*]: event
```

| Transition | Trigger | Guard | Action |
|-----------|---------|-------|--------|
| State1 → State2 | {event} | {condition} | {side effect} |

## 4. Message Types

### Commands (Inbound)

| Command | Description | Key Fields |
|---------|-------------|------------|
| {Command} | {What it requests} | {Important fields} |

### Events (Outbound)

| Event | Description | Key Fields |
|-------|-------------|------------|
| {Event} | {What happened} | {Important fields} |

## 5. Value Objects

| Name | Representation | Description |
|------|---------------|-------------|
| {e.g., Price} | {e.g., 64-bit fixed-point} | {Semantics and constraints} |
