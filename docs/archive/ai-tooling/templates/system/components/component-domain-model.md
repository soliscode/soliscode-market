# {Component Name} — Domain Model

> Component-specific domain concepts, entities, and state.

---

## 1. Entities

### {Entity Name}

| Field | Type | Description |
|-------|------|-------------|
| {field} | {type} | {purpose} |

**Invariants:**
- {Rule that must hold for this entity}

## 2. State Machines

### {Entity} Lifecycle

```mermaid
stateDiagram-v2
    [*] --> State1
    State1 --> State2: event
    State2 --> [*]: event
```

| From | To | Trigger | Guard | Action |
|------|----|---------|-------|--------|
| State1 | State2 | {event} | {condition} | {side effect} |

## 3. Commands and Events

### Commands (Inbound)

| Command | Description | Key Fields |
|---------|-------------|------------|
| {Command} | {What it requests} | {Fields} |

### Events (Outbound)

| Event | Description | Key Fields |
|-------|-------------|------------|
| {Event} | {What happened} | {Fields} |

## 4. Relationships

<!-- How this component's domain objects relate to entities in other components or the system-level domain model. -->

| Local Entity | Relationship | External Entity | Notes |
|-------------|-------------|----------------|-------|
| {Entity} | {references / contains / produces} | {Entity in other component} | {Details} |
