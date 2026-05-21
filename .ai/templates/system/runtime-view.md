# {Project Name} — Runtime View

> Dynamic scenarios, data flows, and sequence diagrams.

---

## 1. Key Scenarios

### Scenario 1: {Name}

**Trigger:** {What initiates this flow}
**Outcome:** {What the system produces}

```mermaid
sequenceDiagram
    participant A as Actor
    participant S as System Component
    participant D as Dependency

    A->>S: request
    S->>D: internal call
    D-->>S: response
    S-->>A: result
```

**Notes:**
- {Any important details about timing, ordering, or error handling}

### Scenario 2: {Name}

**Trigger:** {What initiates this flow}
**Outcome:** {What the system produces}

```mermaid
sequenceDiagram
    participant A as Actor
    participant S as System Component

    A->>S: request
    S-->>A: result
```

## 2. Data Flow

<!-- Show how data moves through the system for the primary use case. -->

```mermaid
graph LR
    input["Input"] --> process["Processing"] --> output["Output"]
```

## 3. Error and Recovery Flows

### {Error Scenario}

- **Condition:** {What goes wrong}
- **Detection:** {How the system detects it}
- **Recovery:** {What the system does}
