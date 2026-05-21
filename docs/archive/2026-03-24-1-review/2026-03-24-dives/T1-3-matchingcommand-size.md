# Dive: T1-3 — MatchingCommand Size "~72 bytes" Stale Across Documents

> Review date: 2026-03-24
> Issue: T1-3 from `docs/reviews/2026-03-24-synthesis.md`

---

## The Issue

The synthesis identified that `MatchingCommand` grew from 72 bytes to 144 bytes when Feature 028 (Order Audit Trail) added two new fields — `receiptTimestampNs` (8 bytes) and `clOrdId` (char[64] = 64 bytes, plus 7 bytes padding) — but the original "~72 bytes" figure was never updated in the upstream design documents that reference it.

The canonical layout in `api-contracts.md` is the **authoritative source** and is already correct at 144 bytes. Every other document that mentions the size is stale.

---

## Provenance of the Size

The `MatchingCommand` has gone through three size iterations:

| Version | Size | Change |
|---------|------|--------|
| Original baseline | 48 bytes | 12 matching-critical fields |
| After Feature 023 (Iceberg) | 56 bytes | Added `displayQty` (int64, 8 bytes) — ICE-32 |
| After Feature 024 (MinQty) | 64 bytes | Added `minimumQty` (int64, 8 bytes) |
| After Feature 028 (Audit Trail) | **144 bytes** | Added `receiptTimestampNs` (int64, 8 bytes) + 7-byte padding + `clOrdId` (char[64], 64 bytes) |

The canonical definition is in `api-contracts.md` (system-design) line 46: **144 bytes total**.

Feature 028 tech-design (`docs/tech-design/features/028-order-audit-trail.md`) also confirms 144 bytes and documents the two-part structure:
- **~72 bytes matching-critical fields**: instrumentId, side, price, qty, orderId, etc.
- **~72 bytes audit enrichment**: `receiptTimestampNs` (8 bytes) + padding (7 bytes) + `clOrdId` (64 bytes)

Note: the split is 64 bytes + 8 bytes + 7 bytes + 64 bytes = 143 bytes of content + 1 byte command type ≈ 144 bytes. The "~72 + ~72" framing is conceptually useful even if not exact halves.

---

## Full Inventory of Stale References

### Category A — System Design (language-agnostic, conceptual references)

These files use "~72 bytes" in narrative or table text. Fix: change to "~144 bytes SBE".

| File | Location | Current text | Correct text |
|------|----------|--------------|--------------|
| `docs/system-design/system/constitution.md` | §Design Principles | `~72 bytes` | `~144 bytes SBE (~72 bytes matching-critical fields + ~72 bytes audit enrichment)` |
| `docs/system-design/system/glossary.md` | MatchingCommand entry | `~72 bytes SBE` | `~144 bytes SBE` |
| `docs/system-design/system/interface-catalog.md` | MatchingCommand row | `~72 bytes SBE` | `~144 bytes SBE` |
| `docs/system-design/system/decisions/001-layer-decoupling.md` | Consequences | `~72 bytes` | `~144 bytes SBE` |
| `docs/system-design/system/decisions/_index.md` | ADR 003 description | `~72 bytes SBE` | `~144 bytes SBE` |
| `docs/system-design/system/decisions/004-transport-and-codec.md` | Rationale | `~72 bytes per command` | `~144 bytes per command` |
| `docs/system-design/system/security.md` | Data classification table, Matching-critical row | `~56 bytes` | `~144 bytes SBE` |
| `CLAUDE.md` | Critical Design Constraints | `~72 bytes SBE` | `~144 bytes SBE (~72 bytes matching-critical fields + ~72 bytes audit enrichment)` |

### Category B — Feature Documents (behavioral/structural references)

| File | Rule / Location | Current text | Correct text |
|------|-----------------|--------------|--------------|
| `docs/system-design/features/023-iceberg-orders/requirements.md` | Rule ICE-32 | `increases from 48 bytes to 56 bytes` | `increased from 48 bytes (pre-Feature 023) to 56 bytes (Feature 023), then to 64 bytes (Feature 024), then to 144 bytes (Feature 028); current canonical size is 144 bytes — see api-contracts.md` |

### Category C — Tech-Design Documents (detailed SBE schema references)

These files have actual SBE schema definitions or byte-level descriptions that show a 72-byte layout. They require the schemas themselves to be updated to the 144-byte layout.

| File | Location | Impact |
|------|----------|--------|
| `docs/tech-design/cross-cutting/serialization.md` | `### MatchingCommand (72 bytes)` heading and schema | Schema needs to be updated to 144-byte layout including new fields |
| `docs/tech-design/interface-catalog.md` | MatchingCommand row | `~72 bytes SBE` → `~144 bytes SBE` |
| `docs/tech-design/traceability.md` | MatchingCommand row, `72 bytes` column | Update to `144 bytes` |
| `docs/tech-design/reference/framework-patterns.md` | `<!-- padding to 72 bytes -->` comment | Update padding comment to reflect 144 bytes |
| `docs/tech-design/features/009-persistence.md` | `original MatchingCommand payload (72 bytes)` | Update to 144 bytes |
| `docs/tech-design/features/008-cancel-on-disconnect.md` | `MatchingCommand schema (templateId=1, 72 bytes)` | Update to 144 bytes |
| `docs/tech-design/modules/market-sequencer-tests.md` | Multiple `72 bytes` references in test cases | Update all test case descriptions to 144 bytes |

---

## How Similar Systems Handle Command Size Documentation

In financial systems that use SBE or similar binary codecs:

**Fix Protocol / FIX Orchestra**: The authoritative source of truth is the machine-readable Orchestra file (XML). Human-readable narrative docs are treated as derived from it, not authoritative. Regeneration from the schema keeps docs in sync.

**Aeron / Chronicle-Net patterns**: Teams using SBE typically have a single authoritative `.xml` schema file from which everything is code-generated. The "source of truth" is the schema, not prose. Narrative docs reference the schema by name and don't embed byte counts.

**Best practice**: A single canonical location (here, `api-contracts.md`) defines the layout. All other documents say "see `api-contracts.md` for the current canonical layout" rather than embedding the byte count. This prevents drift.

The current design has `api-contracts.md` as the canonical source, but other documents repeat the byte count independently — which is what caused this drift.

---

## Root Cause

Feature 028 was designed and added directly to `api-contracts.md` and its own tech-design doc, but did not include a "find all references to the old size and update them" step. The stale references are a natural consequence of having the byte count repeated in narrative text across many documents.

---

## Recommendation

### Immediate: Update all stale byte counts (Category A + B)

Apply the following replacements across Category A and B files:

1. All narrative "~72 bytes" references to `MatchingCommand` → "~144 bytes SBE"
2. Where context is discussing what the payload contains (constitution, CLAUDE.md, ADR 001), use the two-part framing: "~144 bytes SBE (~72 bytes matching-critical fields + ~72 bytes audit enrichment)"
3. Feature 023 ICE-32: rewrite as a historical note documenting the size evolution, pointing to `api-contracts.md` as the canonical current size

### Immediate: Update the security.md data classification table

The "Matching-critical" row says "~56 bytes" (stale figure from Feature 023 era). Update to "~144 bytes SBE".

### Also apply: Category C tech-design documents

The `serialization.md` and related tech-design files contain SBE schema examples showing the 72-byte layout. These should be updated to show the 144-byte layout. The `market-sequencer-tests.md` test case descriptions should also be updated — they are documentation of what the tests verify, not the tests themselves.

### Long-term: Forward reference pattern

Add a note to the bottom of `api-contracts.md` Section 2 (Message Definitions) stating: "The byte counts in this document are the canonical source. Other design documents that mention `MatchingCommand` size should reference this document rather than repeating the count." This prevents future drift when fields are added.

---

## Files to Change (per apply)

**Category A + B (system design, immediately actionable):**
- `docs/system-design/system/constitution.md`
- `docs/system-design/system/glossary.md`
- `docs/system-design/system/interface-catalog.md`
- `docs/system-design/system/decisions/001-layer-decoupling.md`
- `docs/system-design/system/decisions/_index.md`
- `docs/system-design/system/decisions/004-transport-and-codec.md`
- `docs/system-design/system/security.md`
- `CLAUDE.md`
- `docs/system-design/features/023-iceberg-orders/requirements.md`

**Category C (tech-design, also actionable):**
- `docs/tech-design/interface-catalog.md`
- `docs/tech-design/cross-cutting/serialization.md`
- `docs/tech-design/traceability.md`
- `docs/tech-design/reference/framework-patterns.md`
- `docs/tech-design/features/009-persistence.md`
- `docs/tech-design/features/008-cancel-on-disconnect.md`
- `docs/tech-design/modules/market-sequencer-tests.md`
