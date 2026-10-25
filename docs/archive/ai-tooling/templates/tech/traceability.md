# {Project Name} — Traceability

> Maps every system-level design element to its implementation counterpart. Ensures nothing is silently dropped during the system-to-tech transition.

---

## 1. Quality Requirements Traceability

<!-- For each quality scenario in system/quality-requirements.md, identify the tech mechanism that addresses it. A scenario may be addressed by a module, a cross-cutting design, a framework feature, or a combination. -->

| ID | Quality Scenario | Category | Tech Mechanism | Tech Location | Status |
|----|-----------------|----------|----------------|---------------|--------|
| {QR-ID} | {Scenario summary from quality-requirements.md} | {e.g., Latency / Availability / Consistency} | {How the tech addresses it — class, pattern, config, framework feature} | {Module or cross-cutting doc path} | Covered / Partial / Missing |

### Notes

<!-- Call out any quality scenarios that are partially covered or deferred, and explain why. -->

{Notes on partial coverage or deferrals.}

## 2. Domain Model Traceability

<!-- For each entity, value object, aggregate, enum, and state machine in system/domain-model.md, identify the tech class or module that realizes it. -->

### 2.1 Entities and Aggregates

| Domain Concept | Type | Tech Class | Module | Notes |
|---------------|------|-----------|--------|-------|
| {Entity name} | Entity / Aggregate / Value Object | {Fully qualified class name} | {module-name} | {Any divergence from system design} |

### 2.2 Enumerations

| Domain Enum | Values | Tech Type | Module | Notes |
|-------------|--------|----------|--------|-------|
| {Enum name} | {Value list or count} | {Class or SBE enum} | {module-name} | {Any mapping differences} |

### 2.3 State Machines

| State Machine | States | Tech Class | Module | Notes |
|--------------|--------|-----------|--------|-------|
| {State machine name} | {State list or count} | {Class managing transitions} | {module-name} | {Any simplifications or extensions} |

## 3. API Contract Traceability

<!-- For each message type and operation in system/api-contracts.md, identify the tech codec, handler, and wire format. -->

### 3.1 Inbound Messages

| Message | Fields | Codec | Handler | Module | Notes |
|---------|--------|-------|---------|--------|-------|
| {Message name} | {Field count or key fields} | {Codec class} | {Handler class or method} | {module-name} | {Any field differences} |

### 3.2 Outbound Messages

| Message | Fields | Codec | Producer | Module | Notes |
|---------|--------|-------|----------|--------|-------|
| {Message name} | {Field count or key fields} | {Codec class} | {Producing class or method} | {module-name} | {Any field differences} |

### 3.3 Field Mapping

<!-- Only needed if the tech wire format diverges from the system-level field tables. -->

| System Field | System Type | Tech Field | Tech Type | Notes |
|-------------|-------------|-----------|-----------|-------|
| {field name} | {system type} | {tech field name} | {tech type} | {Reason for divergence, if any} |

## 4. Feature Traceability

<!-- For each feature in system/features/, map its requirements to the tech feature design. -->

| Feature ID | Feature Name | System Requirements Doc | Tech Design Doc | Key Tech Modules | Status |
|-----------|-------------|------------------------|----------------|-------------------|--------|
| {NNN} | {Feature name} | {path to requirements.md} | {path to tech feature design} | {modules involved} | Covered / Partial / Missing |

### Requirement-Level Detail

<!-- Expand per feature as needed. Each functional requirement should trace to an tech task or class. -->

#### Feature {NNN}: {Feature Name}

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| {REQ-ID} | {Requirement summary} | {Tech task ID or class} | Covered / Partial / Missing |

## 5. Building Block Traceability

<!-- For each building block in system/building-block-view.md, identify the tech module that realizes it. -->

| Building Block | Responsibility | Tech Module | Key Classes | Notes |
|---------------|---------------|-------------|-------------|-------|
| {Block name} | {System-level responsibility} | {module-name} | {Primary classes} | {Any scope changes} |

### Interface Mapping

<!-- For each interface between building blocks defined at the system level, identify the tech realization. -->

| System Interface | From | To | Tech Type | Tech Location | Notes |
|-----------------|------|-----|----------|---------------|-------|
| {Interface name} | {Source block} | {Target block} | {Java interface, transport, queue} | {Module and class} | {Any changes} |

## 6. Coverage Summary

| Category | Total Items | Covered | Partial | Missing | Coverage |
|----------|------------|---------|---------|---------|----------|
| Quality Requirements | {n} | {n} | {n} | {n} | {pct}% |
| Domain Model | {n} | {n} | {n} | {n} | {pct}% |
| API Contracts | {n} | {n} | {n} | {n} | {pct}% |
| Features | {n} | {n} | {n} | {n} | {pct}% |
| Building Blocks | {n} | {n} | {n} | {n} | {pct}% |
| **Overall** | **{n}** | **{n}** | **{n}** | **{n}** | **{pct}%** |

### Open Gaps

<!-- List any Missing or Partial items that require action. -->

| ID | Category | Item | Gap Description | Priority | Action |
|----|----------|------|----------------|----------|--------|
| {T-1} | {category} | {item name} | {What is missing or incomplete} | High / Medium / Low | {Proposed resolution} |
