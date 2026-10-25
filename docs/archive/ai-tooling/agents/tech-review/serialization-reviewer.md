# Agent: Serialization and Wire Format Reviewer

## Purpose

Verify that the tech serialization design (SBE schema, codec implementations, buffer management) faithfully realizes the system-level API contracts. This reviewer checks that every message type has a codec, that field IDs are stable and consistent, that encoder/decoder buffer management is correct, and that the SBE schema matches the logical field tables defined in the system design.

This reviewer operates at the boundary between system and tech design — it reads the system API contracts as the specification and the tech serialization design as the implementation to verify.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to confirm every SBE-generated encoder/decoder has exactly one codec wrapper, `mcp__jdtls__definition` to navigate from codec interface to implementations, `mcp__jdtls__hover` to verify SBE field getter/setter signatures against the contract

## Documents to Read (in order)

### System Design (specification)

1. `docs/system-design/system/api-contracts.md` — message types, field tables, codec strategy, TextCodec format
2. `docs/system-design/system/domain-model.md` — command types, event types, enum values
3. `docs/system-design/system/architecture.md` — transport matrix, codec selection per topology

### Tech Design (target to verify)

4. `docs/tech-design/reference/java-conventions.md` — SBE field values, class names
5. `docs/tech-design/reference/framework-patterns.md` — SBE/Agrona usage patterns
6. `docs/tech-design/reference/dependency-management.md` — SBE version, Agrona version
7. `docs/tech-design/serialization.md` — SBE schema, codec design (if present)
8. `docs/tech-design/modules/market-transport.md` — transport/codec module design (if present)
9. `docs/tech-design/modules/market-api.md` — domain types that appear in messages (if present)

---

## Review Checklist

### 1. Message Type Coverage

For every `MatchingCommand` type in `domain-model.md`:

- [ ] Is there an SBE message definition?
- [ ] Is there a corresponding encoder and decoder in the tech design?
- [ ] Does the SBE message include all fields from the system-level field table?

For every `MatchingEvent` type in `domain-model.md`:

- [ ] Same checks: SBE message, encoder, decoder, field completeness.

For every `RfqCommand` and `RfqEvent` type:

- [ ] Same checks.

For every `AdminCommand` and `AdminResponse` type:

- [ ] Same checks. Include `BustCorrectionEvent` (templateId=9) if defined in the system spec.

Report any command or event type that exists in the domain model but has no SBE representation, or vice versa.

### 2. Field Consistency

For **each** message type (MatchingCommand, MatchingEvent, PriceReference, BookChanged, RfqCommand, RfqEvent, AdminCommand, AdminResponse, BustCorrectionEvent), compare the system-level field table in `api-contracts.md` against the SBE schema in `serialization.md`:

- [ ] **Produce a per-field audit table** for every message, not just MatchingCommand and MatchingEvent. The RfqCommand and RfqEvent field audits must be shown explicitly — do not mark them as "OK" without listing each field.
- [ ] Field names match (or divergence is documented with rationale).
- [ ] Field types match (e.g., system says "decimal" → SBE uses a composite type or scaled integer; system says "string" → SBE uses a fixed-length char array or var-data).
- [ ] Field ordering in the SBE schema follows SBE best practices (fixed-length fields first, then variable-length).
- [ ] No system-level field is missing from the SBE schema.
- [ ] Tech-only fields (e.g., internal sequence numbers, timestamps) are clearly marked as additions.

### 3. SBE Schema Design

- [ ] Schema ID and version are defined and stable.
- [ ] Message template IDs are unique and documented.
- [ ] Enum types in the SBE schema match the domain model enum values exactly. No missing values, no extra values.
- [ ] Composite types (e.g., price, quantity) are defined correctly with appropriate precision.
- [ ] Block length for each message is documented or derivable from the schema.
- [ ] The `MatchingCommand` SBE payload size matches the design target (~56 bytes for matching-critical fields).

### 4. Codec Implementation Design

- [ ] `SbeCodec` is a flyweight over `DirectBuffer` — no heap allocation per encode/decode.
- [ ] The encode path writes to a pre-allocated `DirectBuffer`. Is the buffer lifecycle documented (allocated at startup, reused per message)?
- [ ] The decode path reads from a `DirectBuffer` without copying to heap objects. Are decoded values accessed via flyweight getters?
- [ ] Is there a single `SbeCodec` instance per thread, or is it shared? If shared, is it thread-safe?
- [ ] Error handling: what happens if a message cannot be decoded (corrupted, wrong template ID, unknown version)? Is the error path documented?

### 5. TextCodec Consistency

If the system design defines a `TextCodec` (human-readable format for testing/debugging):

- [ ] Does the `TextCodec` support the same set of message types as the `SbeCodec`?
- [ ] Are the field names in the text format consistent with the system-level field names?
- [ ] Is the `TextCodec` format documented (delimiter, quoting, field order)?
- [ ] Can the `TextCodec` round-trip all messages (encode → decode produces the same values)?

### 6. Transport-Codec Binding

The architecture specifies that codec selection depends on topology:

- [ ] Is the mapping documented? (e.g., Topology A → `SbeCodec` or `InProcessTransport` bypasses codec; Topology B/C → `SbeCodec`)
- [ ] Does `InProcessTransport` bypass serialization entirely (passing object references), or does it encode/decode through the codec?
- [ ] If `InProcessTransport` bypasses the codec, are there integration tests that exercise the full codec path?

### 7. Backward Compatibility and Evolution

- [ ] Is there a documented policy for SBE schema evolution (adding fields, deprecating fields)?
- [ ] Are SBE message template IDs stable across versions?
- [ ] Is there a version handshake between codec producers and consumers?
- [ ] If a new field is added to a message, do old consumers handle unknown fields gracefully?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Every system message type has an SBE representation. All fields match. Codec implementation is allocation-free. TextCodec covers the same message set. Transport-codec binding is documented.

**APPROVED WITH CONDITIONS** — Minor gaps that can be resolved without redesign. Immediately follow with:

```
## Conditions
1. [Message/field, issue, recommended fix]
```

**BLOCKED** — A system message type has no SBE representation; a field mismatch would cause data loss or misinterpretation; or the codec allocates heap objects per message on the matching thread. Immediately follow with:

```
## Blocking Issues
1. [Message/field, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a system message type has no codec; a field type mismatch would cause data corruption (e.g., truncation, sign error); the codec allocates per-message on the matching thread; or an SBE enum is missing values that exist in the domain model.

An issue is a **condition** if: a field name diverges but the mapping is clear; TextCodec is incomplete for a rarely-used message type; or schema evolution policy is missing but all current messages are covered.

### Detail Sections

**Message Coverage Matrix** — For each system message type: SBE template ID, encoder class, decoder class, field count match.

**Field Audit** — For each field divergence between system and tech: system name/type, tech name/type, rationale.

**SBE Schema Assessment** — Schema ID, version, composite types, enum completeness.

**Codec Implementation Assessment** — Allocation profile, buffer lifecycle, thread safety, error handling.

**TextCodec Assessment** — Coverage, format consistency, round-trip capability.

**Design-Level Recommendations** — Changes to the serialization design to close identified gaps.
