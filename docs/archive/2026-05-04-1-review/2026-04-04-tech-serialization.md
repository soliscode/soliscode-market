# Tech Review: Serialization and Wire Format — 2026-04-04

> Reviewer: .ai/agents/tech-review/serialization-reviewer.md

## Review Status: BLOCKED

---

## Blocking Issues

**B-1: MatchingCommand SBE block length is 72 bytes; system specification is 144 bytes — audit fields missing**

`api-contracts.md` declares `MatchingCommand` as 144 bytes (72 bytes matching-critical + `receiptTimestampNs` 8 bytes + `clOrdId` 64 bytes). `serialization.md §1.2` defines `blockLength="72"` and omits both fields. In Topology B/C, audit fields are never written to wire. Data-loss defect for Feature 028.

**Recommended fix:** Add `receiptTimestampNs` (id=13, int64, offset=72) and `clOrdId` (id=14, char[64], offset=80). Update `blockLength` to 144. Update all buffer pre-allocation sizes.

---

**B-2: MatchingEvent SBE block length is 52 bytes; system specification is 136 bytes — three audit fields missing**

`api-contracts.md` declares `MatchingEvent` as 136 bytes with `receiptTimestampNs`, `executionTimestampNs`, padding, and `clOrdId`. `serialization.md` defines `blockLength="52"`. All three fields required for CAT/MiFID II records per Feature 028.

**Recommended fix:** Add the three audit fields. Update `blockLength` to 136. Update encode buffer from 52 to 136 bytes.

---

**B-3: BustCorrectionEvent has no SBE message definition**

`api-contracts.md` defines `BustCorrectionEvent` as 168 bytes (event type=4, 13 fields). No SBE schema entry, no templateId, no encoder/decoder exists. Bust/correction path cannot function in Topology B/C.

**Recommended fix:** Add SBE message (templateId=9), all 13 fields. Add `SbeBustCorrectionEncoder`/`Decoder` to `market-transport.md`.

---

**B-4: AdminCommand `parameter` field type mismatch — int32 vs int64**

`api-contracts.md` specifies `parameter` as int64 (8 bytes). SBE schema uses int32 (4 bytes). Values exceeding `Integer.MAX_VALUE` silently truncated.

**Recommended fix:** Change `parameter` from int32 to int64. Update `blockLength` from 28 to 32.

---

**B-5: AdminResponse SBE schema uses variable-length payload; system spec defines fixed 280 bytes**

System spec: fixed 280-byte message (`status` at offset 0, 7-byte padding, `correlationId` at offset 8, `sequenceNumber` at offset 16, `payload` as char[256] at offset 24). SBE schema: `blockLength="19"` with variable-length data, field ordering inverted (`correlationId` first). Framing incompatibility.

**Recommended fix:** Align SBE schema with system spec: fixed `blockLength="280"`, correct field ordering.

---

**B-6: RfqCommand SBE schema omits `quoteType` field**

`cross-cutting/serialization.md §3` lists `quoteType` (uint8, offset 5). `serialization.md §1.2` omits it. Inter-document inconsistency creates encoder/decoder drift.

**Recommended fix:** Add `quoteType` (uint8, id=13, offset=5) to canonical `serialization.md` RfqCommand schema.

---

## Conditions

**C-1: `eventType=4` conflict — BustCorrection (system spec) vs PhaseChange (tech design)**

`api-contracts.md` assigns eventType 4 to BustCorrection. Tech design assigns 4 to PhaseChange, 5 to KillSwitchAck. Three-way conflict. Recommended fix: reassign values with `api-contracts.md` as authority: 1=ExecReport, 2=BookChanged, 3=PriceReference, 4=BustCorrection, 5=PhaseChange, 6=KillSwitchAck.

**C-2: AdminCommand/AdminResponse layouts absent from `cross-cutting/serialization.md`**

Completeness gap. Should be added once B-4/B-5 fixes are applied.

**C-3: `SbeCodec` encode path allocates `new UnsafeBuffer` per call**

Per-call allocation on session thread. Minor but violates allocation contract spirit. Recommended fix: pre-allocate per-session `UnsafeBuffer` and use `wrap()`.

**C-4: No documented SBE schema evolution policy**

No version increment policy, no backward compatibility rules. Recommended fix: add evolution policy section.

**C-5: `cross-cutting/serialization.md` shows 144-byte MatchingCommand but `serialization.md` shows 72-byte**

Internal tech-design inconsistency. Resolution follows from B-1 fix.

**C-6: TextCodec covers only 4 of 9 message types**

Documented limitation. BustCorrectionEvent, AdminCommand, AdminResponse, RfqCommand, RfqEvent excluded.

**C-7: BookChanged buffer sizing ambiguity**

System spec: `16 + depth × 32` bytes (includes sequence number). SBE schema: `8 + depth × 32`. Unclear whether sequence number is in SBE block or transport header.

---

## Message Coverage Matrix

| System Message Type | Template ID | System Size | SBE Size | Status |
|---------------------|-------------|-------------|----------|--------|
| MatchingCommand | 1 | 144 bytes | 72 bytes | BLOCKED (B-1) |
| MatchingEvent | 2 | 136 bytes | 52 bytes | BLOCKED (B-2) |
| PriceReference | 3 | 24 bytes | 24 bytes | OK |
| BookChanged | 4 | 16 + depth×32 | 8 + depth×32 | CONDITION (C-7) |
| BustCorrectionEvent | (none) | 168 bytes | Not defined | BLOCKED (B-3) |
| RfqCommand | 5 | 72 bytes | 72 bytes (missing quoteType) | BLOCKED (B-6) |
| RfqEvent | 6 | 48 bytes | 48 bytes | OK |
| AdminCommand | 7 | 32 bytes | 28 bytes | BLOCKED (B-4) |
| AdminResponse | 8 | 280 bytes fixed | 19 bytes + variable | BLOCKED (B-5) |

---

## Field Audit

| Message | System Field | System Type | SBE Type | Issue |
|---------|-------------|-------------|----------|-------|
| MatchingCommand | receiptTimestampNs | int64 | (absent) | BLOCKING |
| MatchingCommand | clOrdId | char[64] | (absent) | BLOCKING |
| MatchingEvent | receiptTimestampNs | int64 | (absent) | BLOCKING |
| MatchingEvent | executionTimestampNs | int64 | (absent) | BLOCKING |
| MatchingEvent | clOrdId | char[64] | (absent) | BLOCKING |
| AdminCommand | parameter | int64 | int32 | BLOCKING: truncation |
| AdminResponse | status | uint8, offset 0 | uint8, offset 8 | BLOCKING: ordering |
| AdminResponse | payload | char[256] fixed | variable-length | BLOCKING: format mismatch |
| RfqCommand | quoteType | uint8 | (absent) | BLOCKING |
| BookChanged | sequenceNumber | int64 | (ambiguous) | CONDITION |

---

## Codec Implementation Assessment

- **Allocation profile:** Substantially allocation-free except C-3 (`new UnsafeBuffer` per encode call)
- **Buffer lifecycle:** Documented clearly; flyweight validity contract explicit
- **Thread safety:** One `SbeCodec` per thread, correctly documented
- **Error handling:** Minimal — `IllegalArgumentException` on malformed input, caught by transport

---

## Design-Level Recommendations

**Priority 1 — fix before any Topology B/C implementation:**
1. Extend MatchingCommand SBE to 144 bytes (B-1)
2. Extend MatchingEvent SBE to 136 bytes (B-2)
3. Define BustCorrectionEvent SBE message, templateId=9 (B-3)
4. Fix AdminCommand parameter int32→int64 (B-4)
5. Fix AdminResponse to fixed 280-byte format (B-5)

**Priority 2 — resolve before codec integration tests:**
6. Resolve eventType value conflict (C-1)
7. Add quoteType to RfqCommand SBE schema (B-6)
8. Clarify BookChanged buffer layout (C-7)
9. Fix SbeCodec.encode() allocation (C-3)

**Priority 3 — governance:**
10. Add SBE schema evolution policy (C-4)
11. Add AdminCommand/AdminResponse to cross-cutting/serialization.md (C-2)
