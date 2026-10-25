# {Project Name} — Deployment View

> Topologies, infrastructure mapping, and operational concerns.

---

## 1. Deployment Topologies

### Topology A — {Name}

{Description of this topology and when to use it.}

```mermaid
graph TD
    subgraph "Host / Environment"
        component1["Component 1"]
        component2["Component 2"]
    end
```

**Characteristics:**
- {Key property, e.g., "All components in one process"}
- {Trade-off, e.g., "No persistence, development only"}

### Topology B — {Name}

{Description of this topology and when to use it.}

```mermaid
graph TD
    subgraph "Host 1"
        component1["Component 1"]
    end
    subgraph "Host 2"
        component2["Component 2"]
    end
    component1 -->|"protocol"| component2
```

## 2. Infrastructure Requirements

| Component | Resource Requirements | Notes |
|-----------|----------------------|-------|
| {Component} | {CPU, memory, disk, network} | {Constraints or recommendations} |

## 3. Configuration

<!-- How topology is selected and configured. -->

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| {Config key} | {Allowed values} | {Default} | {What it controls} |

## 4. Operational Concerns

| Concern | Approach |
|---------|----------|
| {e.g., Monitoring} | {How it is handled} |
| {e.g., Scaling} | {How it is handled} |
| {e.g., Backup / Recovery} | {How it is handled} |
