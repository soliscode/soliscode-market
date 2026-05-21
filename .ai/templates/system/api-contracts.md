# {Project Name} — API Contracts

> Logical operations, semantics, and field definitions. Language-agnostic.

---

## 1. Wire Format Overview

<!-- Describe the encoding approach: binary, JSON, text, etc. This section defines the logical contract, not the implementation. -->

{Brief description of the wire format strategy.}

## 2. Message Definitions

### {Message Name}

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| {field} | {logical type} | Yes/No | {semantics} |

**Semantics:**
- {Important behavioral rules for this message}

### {Message Name}

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| {field} | {logical type} | Yes/No | {semantics} |

## 3. Protocol Interactions

### {Operation Name}

- **Request:** {Message type}
- **Response:** {Message type(s)}
- **Error:** {Error message type or code}
- **Idempotency:** {Yes/No/Conditional}

## 4. Error Codes

| Code | Name | Description | Recovery |
|------|------|-------------|----------|
| {code} | {name} | {when this occurs} | {what the client should do} |

## 5. Versioning Strategy

<!-- How the API evolves: backward compatibility rules, version negotiation, deprecation policy. -->

{Description of versioning approach.}
