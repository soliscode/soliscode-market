# HOWTO: Serialization

> Guide for the agent responsible for populating [serialization.md](serialization.md).

---

## 1. Purpose

Maps the system-level API contracts (logical message definitions) to concrete wire formats, codecs, and schema management. Defines how messages are encoded, decoded, versioned, and how performance constraints are met.

**Consumers:** Module design agents use codec classes in their designs. The build-and-ci agent configures code generation for schema-driven codecs. The test infrastructure agent creates test helpers for message construction. The traceability agent verifies every API contract message has a codec implementation.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| API contracts | `system/api-contracts.md` | Logical message definitions to map to wire format |
| Domain model | `system/domain-model.md` | Entity fields and value objects for encoding |
| Tech stack | `tech/reference/tech-stack.md` | Serialization library (SBE, protobuf, etc.) |
| Quality requirements | `system/quality-requirements.md` | Allocation-free and latency constraints |
| Technology decisions | `tech/reference/tech-decisions.md` | Serialization format decision rationale |
| Human designer | Conversation | Schema design choices, field encoding decisions |

## 3. Process

1. **Design the codec architecture.** Define the abstraction layer — how encoding/decoding is selected and swapped. Most projects need at least a production codec and a debug/test codec.
2. **Create the schema definition.** Map each API contract message to a schema in the chosen format. Assign wire types and sizes for each field.
3. **Define message layouts.** For each message, specify the field-by-field wire layout with types, sizes, and encoding notes.
4. **Document versioning rules.** How do messages evolve without breaking existing consumers?
5. **Characterize performance.** For each codec, estimate encode/decode costs and document allocation behavior.

**When to involve the human designer:** Schema design decisions (field sizes, encoding choices) may need human input for domain-specific constraints. Always propose based on the API contracts and comparable systems.

**How to present decisions:** "For price encoding in SBE, the options are: (1) fixed-point long with 8 decimal places — simple, covers most financial prices, used by CME's iLink protocol; (2) floating-point double — flexible range but binary representation causes precision issues; (3) decimal with mantissa/exponent — maximum precision but more complex encoding. Given that this is a financial system where exact price representation matters, I recommend option 1 (fixed-point long with 8 decimals). It's the industry standard for SBE-based financial protocols."

## 4. Section-by-Section Guidance

### Section 1: Codec Architecture

- **What it captures:** The codec abstraction and available implementations.
- **How to populate:** Define the interface (e.g., `Codec` with `encode()` and `decode()` methods) and list each implementation. Common setup: a binary codec for production and a text codec for debugging/testing. Derive from the tech stack. When the architecture could be structured multiple ways, recommend: "I recommend a `Codec` interface in the API module with `SbeCodec` in the transport module and `TextCodec` for testing. This follows the strategy pattern and allows topology-specific codec selection. Most systems with multiple wire formats use this approach."
- **Completeness check:** Every codec from the tech stack is listed with its use case. The abstraction allows swapping at configuration time.

### Section 2: Schema Definition

- **What it captures:** Where the schema lives and what it produces.
- **How to populate:** Specify the schema file location, its format, and the generated output. Derive from the project layout and build-and-ci documents. Standard approach for SBE: "Schema file at `market-transport/src/main/resources/sbe/messages.xml`. SBE compiler generates Java flyweight classes to `target/generated-sources/sbe/`. Generation runs in the Maven `generate-sources` phase."
- **Completeness check:** Schema file location matches the project layout. Generated output location matches the build-and-ci document.

### Section 3: Message Layout

- **What it captures:** Per-message wire format with field types, sizes, and encoding details.
- **How to populate:** For each message from the API contracts, map logical fields to wire types. Use the value object definitions for encoding choices. For each field, specify: wire type (uint32, int64, etc.), size in bytes, and any encoding notes (fixed-point scale, enum mapping). When a field's encoding could go multiple ways, propose based on the library's conventions: "OrderId is a logical identifier. In SBE, I recommend `uint64` (8 bytes) — large enough for monotonic sequence numbers and avoids allocation. LMAX uses uint64 for order IDs in their SBE schemas."
- **Completeness check:** Every message from the API contracts has a layout. Every field has a wire type and size. Field sizes match the library's alignment requirements.

### Section 4: Versioning and Evolution

- **What it captures:** Rules for message schema evolution.
- **How to populate:** Derive from the API contracts' versioning strategy. Common rules for binary protocols: "Fields may be added at the end only. Removed fields become reserved padding. Schema version is embedded in the message header." Present as settled if the API contracts already specify a strategy: "The API contracts specify additive-only versioning. For SBE, this maps to: (1) new fields added after existing fields in the schema, (2) field IDs are never reused, (3) the `schemaVersion` in the SBE header is incremented on each schema change."
- **Completeness check:** Rules cover adding fields, removing fields, and adding new message types. Rules are compatible with the chosen serialization library.

### Section 5: Performance Characteristics

- **What it captures:** Encode/decode cost and allocation behavior per codec.
- **How to populate:** For the production codec, provide estimates based on the library's characteristics. For SBE: "Encode: O(1) per field — direct buffer writes with no allocation. Decode: O(1) per field — flyweight access to the underlying buffer with no object creation. Total allocation: zero — both encoder and decoder are flyweights over a pre-allocated DirectBuffer." For the debug/test codec, note that allocation is acceptable: "TextCodec allocates String objects on encode/decode — acceptable for debugging and testing, not for the hot path."
- **Completeness check:** Every codec has performance estimates. Allocation behavior is documented and consistent with the concurrency document's allocation strategy.

## 5. Quality Criteria

- [ ] Every API contract message has a wire layout with field types and sizes
- [ ] Codec architecture allows implementation swapping
- [ ] Schema location and generation are consistent with project layout and build-and-ci
- [ ] Versioning rules are compatible with the serialization library
- [ ] Performance characteristics are documented for every codec
- [ ] Zero-allocation claims are specific and verifiable
- [ ] Field encodings are consistent with value object definitions from the domain model

## 6. Common Pitfalls

- **Mismatched field names:** If the API contract calls it `orderId` and the schema calls it `orderID`, downstream agents will be confused. Use exact names from the API contracts.
- **Ignoring alignment:** Binary protocols often require field alignment (e.g., 8-byte fields at 8-byte offsets). The schema must respect the library's alignment rules.
- **Over-specifying the debug codec:** The text/debug codec exists for human readability and testing. Don't optimize it — it's not on the hot path.
- **Forgetting the message header:** Most binary protocols have a header (message type, length, schema version) that precedes the payload. Document it.
- **Schema evolution without testing:** Versioning rules need tests — write a message with schema version N, read it with version N+1, and verify backward compatibility.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Codec classes and interfaces for their designs | Section 1 |
| Build-and-ci agent | Code generation configuration | Section 2 |
| Test infrastructure agent | Message builders and test codecs | Sections 1, 3 |
| Traceability agent | Message-to-codec mapping for coverage | Sections 1, 3 |
| Concurrency agent | Allocation behavior verification | Section 5 |
