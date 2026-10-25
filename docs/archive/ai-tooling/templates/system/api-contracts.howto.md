# HOWTO: API Contracts

> Guide for the agent responsible for populating [api-contracts.md](api-contracts.md).

---

## 1. Purpose

Defines the logical wire format — message definitions, field tables, protocol interactions, error codes, and versioning strategy. This is the contract between the system and its clients (and between internal components at the system design level). It is tech-neutral: field types are logical, not implementation-specific.

**Consumers:** The tech serialization agent maps these logical messages to concrete wire formats (SBE, protobuf, JSON). The tech module design agents use message definitions to design handlers and codecs. The traceability agent verifies every message has a tech codec and handler.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Domain model | `system/domain-model.md` | Entities and message types to derive field tables from |
| Context and scope | `system/context-and-scope.md` | Actor interactions that define which messages are needed |
| Feature requirements | `system/features/*/requirements.md` | Rules that determine message semantics and edge cases |
| Quality requirements | `system/quality-requirements.md` | Performance constraints that influence wire format approach |
| Solution strategy | `system/solution-strategy.md` | Communication model that determines message style |
| Human designer | Conversation | Protocol selection, field semantics, versioning decisions |

## 3. Process

1. **Start from the domain model message types.** The domain model's Commands and Events tables provide the candidate message list. Each command becomes an inbound message; each event becomes an outbound message.
2. **Build field tables.** For each message, derive fields from the domain model entity fields. Use logical types (quantity, price, timestamp, identifier, enum) — not implementation types. For each field, determine if it is required or optional.
3. **Define protocol interactions.** For each operation (a request-response pair), specify the request message, possible response messages (including errors), and idempotency.
4. **Catalog error codes.** Define a comprehensive error code table. Each code needs a name, description of when it occurs, and guidance for client recovery.
5. **Define versioning strategy.** Document how the API will evolve — backward compatibility rules, deprecation policy.
6. **Cross-reference with domain model.** Verify that every entity field referenced in any message appears in the domain model, and every domain model message type has a contract definition.

**When to involve the human designer:** Protocol choice (FIX, proprietary binary, REST, etc.) is a key decision. Present options with comparable system precedents. Field semantics (e.g., how price is represented, what precision is required) often need human input.

**How to present decisions:** "For the wire format approach, the main options are: (1) adopt an industry standard protocol (e.g., FIX for financial systems) — well-understood by clients, extensive tooling, but constrained by the standard's field definitions; (2) proprietary binary protocol — maximum flexibility and performance, but clients need custom integration; (3) text-based protocol (JSON/REST) — easiest for clients to integrate, but higher serialization overhead. Most institutional trading venues use FIX for client-facing communication and a proprietary binary format internally. I recommend FIX for external communication with an internal binary format for performance-critical paths."

## 4. Section-by-Section Guidance

### Section 1: Wire Format Overview

- **What it captures:** The overall encoding strategy.
- **How to populate:** Describe the logical approach — binary vs. text, fixed-size vs. variable-size, schema-driven vs. schema-less. Do not name specific technologies. When the approach is unclear, present options with trade-offs: "Fixed-size binary messages are fastest to encode/decode and predictable in memory, but harder to evolve. Variable-size schema-driven formats (like protobuf/SBE) balance performance with evolvability. Most low-latency systems use a schema-driven binary format. I recommend that approach."
- **Completeness check:** The strategy is clear enough that a tech agent can select a specific codec technology.

### Section 2: Message Definitions

- **What it captures:** Per-message field tables with logical types.
- **How to populate:** For each message from the domain model:
  - List every field with its logical type, required/optional status, and description.
  - Use domain types from the value objects table (e.g., "Price" not "64-bit integer").
  - Add semantic notes below the table for behavioral rules (e.g., "if TimeInForce is IOC, the order is cancelled if not immediately fillable").
  When a field's type is ambiguous, present the options: "Quantity could be integral (whole units only) or decimal (fractional shares). Most equity markets use integral quantities. Crypto and FX markets use decimal. Which applies to this system?"
- **Completeness check:** Every message from the domain model has a field table. Every field has a type and description. Required/optional is specified for every field.

### Section 3: Protocol Interactions

- **What it captures:** Request-response pairings for each operation.
- **How to populate:** For each actor action from context-and-scope, define the operation: what the client sends, what the system responds with (success and error), and whether the operation is idempotent. When idempotency is unclear, recommend: "Order submission is typically non-idempotent — each submission creates a new order, even if the content is identical. Order cancellation is typically idempotent — cancelling an already-cancelled order is harmless. I recommend following these conventions."
- **Completeness check:** Every actor interaction has a corresponding operation. Every operation specifies success and error responses.

### Section 4: Error Codes

- **What it captures:** Enumerated error codes with recovery guidance.
- **How to populate:** Derive from feature requirements (what can go wrong?) and from the error cases in protocol interactions. Each code needs: a numeric or symbolic code, a name, when it occurs, and what the client should do about it. Follow established conventions when applicable: "FIX uses OrdRejReason values for order rejects. I recommend aligning with FIX reject reasons where they apply, and using a project-specific range for custom errors."
- **Completeness check:** Every error response in Section 3 maps to an error code. No two codes overlap.

### Section 5: Versioning Strategy

- **What it captures:** How the API evolves without breaking clients.
- **How to populate:** Present the common versioning approaches: "The main options are: (1) additive-only — new fields added at the end, old clients ignore them; (2) explicit version negotiation — client declares a version at connection time; (3) breaking changes with migration windows. Most binary protocols use additive-only for minor changes. I recommend additive-only with a deprecation policy for field removal." Confirm with the human.
- **Completeness check:** The strategy addresses: adding fields, removing fields, and adding new message types.

## 5. Quality Criteria

- [ ] Every domain model message type has a contract definition with a field table
- [ ] All field types are logical — no implementation types (no "long", "int", "String")
- [ ] Every field is marked required or optional
- [ ] Every actor interaction from context-and-scope has a protocol interaction
- [ ] Error codes cover all error responses — no gaps
- [ ] Versioning strategy addresses additions, removals, and new message types
- [ ] Messages and fields are consistent with the domain model — same names, same concepts

## 6. Common Pitfalls

- **Implementation types in field tables:** Saying "int64" instead of "quantity" or "identifier" couples the contract to a implementation. Use logical types.
- **Missing error cases:** Happy path messages are easy to define. Error responses get overlooked. For every request, ask: "What are all the reasons this could fail?"
- **Inconsistent naming:** If the domain model calls it "OrderId" and the API contract calls it "orderId" or "order_id", downstream agents will be confused. Use the exact same names as the domain model.
- **Forgetting protocol-level messages:** Beyond business messages, most protocols need session-level messages (heartbeat, logon, logout, sequence reset). Note these even if the semantics are borrowed from a standard protocol.
- **Over-specifying layout:** This document defines the logical contract. Byte offsets, encoding details, and memory layout belong in the tech serialization document.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech serialization agent | Message definitions to map to wire format | Sections 1, 2 |
| Tech module design agents | Message types to design handlers for | Sections 2, 3 |
| Tech error model agent | Error codes to map to exception hierarchy | Section 4 |
| Feature design agents | Protocol interactions for feature-specific flows | Section 3 |
| Traceability agent | Complete message list to verify tech coverage | All sections |
| Glossary agent | Message names and field names to define | Section 2 |
