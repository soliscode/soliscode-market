# {Project Name} — Context and Scope

> System boundary, actors, and external integrations.

---

## 1. System Context

<!-- High-level description of what the system is and where it sits in the broader landscape. -->

{One-paragraph description of the system and its purpose.}

## 2. Actors

| Actor | Type | Description |
|-------|------|-------------|
| {Actor name} | Human / System | {What they do and why they interact with the system} |

## 3. External Integrations

| System | Direction | Protocol / Interface | Description |
|--------|-----------|---------------------|-------------|
| {External system} | Inbound / Outbound / Bidirectional | {Protocol} | {What data flows and why} |

## 4. Context Diagram

<!-- C4 Level 1: system context diagram showing the system, actors, and external systems. -->

```mermaid
graph TD
    actor1["Actor 1"] -->|"interaction"| system["System"]
    system -->|"interaction"| external1["External System 1"]
```

## 5. Boundaries

### In Scope

- {What this system is responsible for}

### Out of Scope

- {What is explicitly excluded}
