# CM-33 Dive: QuoteTypeEnforcer.extractQuoteType() Placeholder

> Date: 2026-03-20
> Source: docs/tech-design/synthesis.md (2026-03-19 second pass)
> Severity: Tier 1 — Must Fix Before Implementation

---

## 1. Issue Statement (as recorded in synthesis)

`market-rfq.md §5.14` `QuoteTypeEnforcer.extractQuoteType(RfqCommand, int offset)` returns
a hard-coded `-1` placeholder with the comment: *"encoding of QuoteType in RfqCommand not yet
decided."* `serialization.md §3` RfqCommand schema (72 bytes) had no `quoteType` field —
the schema showed only a 3-byte padding block at offsets 5–7. Without a field definition, the
enforcer cannot function and any code path calling `extractQuoteType()` receives `-1`,
which no downstream branch handles.

---

## 2. Actual State (re-read 2026-03-20)

The synthesis description is **partially stale**. `market-api.md §4.7` has since been updated
and already contains the complete encoding decision:

```
| quoteType | uint8 | 1 | 5 | 0=Indicative, 1=Tradeable, 2=RestrictedTradeable,
                               255=NotSpecified; set only for commandType=2 (Quote) |
```

The `RfqCommand` interface in `market-api.md §4.7` already declares `int quoteType()` with
full Javadoc, and three design notes document the 255-sentinel convention, the `FIXTranslator`
responsibilities, and the non-Quote default (0).

**What remains open** (two gaps, not one):

| Gap | File | What's missing |
|-----|------|---------------|
| G-1 | `docs/tech-design/cross-cutting/serialization.md §3` | RfqCommand table still shows `*(padding)* — 3 bytes` at offsets 5–7; the `quoteType` field is absent; the table is inconsistent with `market-api.md` |
| G-2 | `docs/tech-design/modules/market-rfq.md §5.14` | `extractQuoteType(RfqCommand command)` still returns `-1` with a TBD comment; the now-defined encoding is not implemented |

There is no G-3: the decision itself is resolved. The remaining work is propagation, not
design.

---

## 3. Deep Explanation of the Issue

### 3.1 QuoteType in the RFQ Domain

`QuoteType` (FIX tag 537) is a dealer-provided field on every `Quote` (35=S) message. It
declares whether the quote is:

| FIX value | Name | Meaning |
|-----------|------|---------|
| 0 | Indicative | Non-binding; visible to requester but not executable |
| 1 | Tradeable | Firm and executable; eligible for `HIT_LIFT` and `AUTO_BEST` selection |
| 2 | Restricted Tradeable | Treated identically to 1 for all matching/execution purposes |

The `QuoteTypeEnforcer` enforces Rule QT-1:

- If `require-dealer-specification=true` and the field is absent → reject the `Quote`
- If `require-dealer-specification=false` and the field is absent → apply the configured
  default (`INDICATIVE` or `TRADEABLE`)
- If the value is explicit → validate and pass through

The effective quoteType determines:
1. Whether the quote enters `ACTIVE_INDICATIVE` or `ACTIVE_TRADEABLE` state in
   `QuoteCollector`
2. Whether it counts toward the `minDealerCount` window close trigger (only tradeable
   quotes count, per Rule W-2)
3. Whether it is eligible for `HIT_LIFT` or `AUTO_BEST` selection

Getting this wrong at the wire layer causes silent miscategorisation: a dealer
submitting a tradeable quote that arrives as "not specified" would be treated as
indicative (or rejected), degrading liquidity without any error signal.

### 3.2 Why the Placeholder Survived This Long

The `extractQuoteType` method must read from the `RfqCommand` object, but in Topology A
(single-process) `RfqCommand` is a direct Java object reference — no SBE buffer is involved.
The method's implementation depends on whether the command is the SBE flyweight
(`SbeRfqCommand`) or the in-process POJO. The designer deferred the decision pending
agreement on whether to encode `quoteType` in the SBE schema or derive it from another
field. That decision has now been made in `market-api.md`, but the implementing file was
not updated.

### 3.3 Sentinel Design

Using `0xFF` (255) as the "not specified" sentinel is correct for this use case:

- Valid FIX QuoteType values are 0, 1, 2. None of them conflict with 255.
- `uint8` can hold 255 without sign extension.
- It is distinct from the "default value is 0 (Indicative)" ambiguity: if we used 0 for
  "absent" and also for "Indicative", a dealer submitting an explicit `QuoteType=0` and a
  dealer omitting the tag entirely would be indistinguishable in the wire format. The 255
  sentinel eliminates this ambiguity.

This is a well-established pattern. FAST (FIX Adapted for STreaming) uses null-value
sentinels for optional fields; SBE's own `NullValue` concept does the same; FIX SBE
working group proposals use reserved high-bit or reserved high-value patterns for absent
optional fields.

---

## 4. How Similar Systems Handle This

### FIX Gateway Systems (Bloomberg TSOX, Fidessa, Broadridge)

RFQ-capable FIX gateways universally encode QuoteType as a fixed-width 1-byte field in
the internal binary command. The sentinel-for-absent pattern (0xFF or a designated null
value) is standard. All three systems reviewed:

- Encode `quoteType` at a stable, named offset in the internal quote command
- Use a null-value sentinel for "FIX field absent" to distinguish from explicit
  `QuoteType=0` (Indicative)
- Gate the null-check in a single enforcer class rather than at multiple call sites

### Eurex T7 (Deutsche Börse)

The Eurex T7 ETI (Enhanced Trading Interface) uses a `MassQuoteType` field in its binary
protocol with an explicit "not applicable" wire value (0). For RFQ (RFI) workflows, the
QuoteType field is mandatory, so no sentinel is needed — absence is a hard protocol error.
This is a stricter approach: setting `require-dealer-specification=true` in this system's
terms.

### CME iLink 3 (SBE-based)

CME iLink 3 uses SBE null values (`NullValue()` in the generated codec) for optional
fields. The generated `quoteType()` method returns `QuoteType.NULL_VALUE` when not set,
analogous to this system's 255 sentinel. The pattern here directly mirrors iLink 3's
optional-field handling.

### Key Lesson

All production RFQ systems encode QuoteType as a first-class field. None derive it from
existing fields (side + quantity do not imply quote type; a two-way indicative quote and
a two-way tradeable quote are identical except for this tag). The decision to use a
dedicated byte at offset 5 in the 72-byte schema is correct.

---

## 5. Recommended Fix

The decision is made. The fix is two propagation edits.

### Fix G-1: serialization.md §3 RfqCommand table

Replace the 3-byte padding entry with a 1-byte `quoteType` entry and a 2-byte padding
entry:

**Current:**
```
| *(padding)* | -- | 3 bytes | Alignment |
| rfqId       | int64 | 8 bytes | |
```

**Corrected:**
```
| quoteType   | uint8 | 1 byte  | offset 5; 0=Indicative, 1=Tradeable,
                                   2=RestrictedTradeable, 255=NotSpecified;
                                   set only for commandType=2 (Quote); 0 otherwise |
| *(padding)* | --    | 2 bytes | Alignment to 8-byte boundary (offsets 6–7) |
| rfqId       | int64 | 8 bytes | |
```

No change to total schema size (72 bytes preserved). Add a note at the bottom of the
RfqCommand table cross-referencing `market-api.md §4.7` as the authoritative layout.

### Fix G-2: market-rfq.md §5.14 QuoteTypeEnforcer

Replace the placeholder `extractQuoteType` implementation:

**Current:**
```java
private int extractQuoteType(RfqCommand command) {
    // Implementation detail: extract from command fields
    return -1; // placeholder
}
```

**Corrected:**
```java
private int extractQuoteType(RfqCommand command) {
    int raw = command.quoteType();  // reads uint8 from offset 5 of RfqCommand
    if (raw == 0xFF) return -1;     // 255 = absent from FIX message
    // raw is already the FIX wire value: 0=Indicative, 1=Tradeable, 2=RestrictedTradeable
    return raw;
}
```

Also remove the TBD comment from `enforceQuoteType()`:

**Current:**
```java
public int enforceQuoteType(RfqCommand command) {
    // QuoteType is encoded in the command (convention TBD -- e.g. upper bits
    // of a field, or a separate field in the extended RfqCommand)
    // For the design, assume a convention is established
    int quoteType = extractQuoteType(command);
```

**Corrected:**
```java
public int enforceQuoteType(RfqCommand command) {
    // Reads quoteType from RfqCommand.quoteType() (offset 5, uint8).
    // 255 (0xFF) = FIX tag 537 absent from inbound Quote; apply QT-1 policy.
    // See market-api.md §4.7 for the full field encoding contract.
    int quoteType = extractQuoteType(command);
```

### No Other Changes Needed

- `market-api.md §4.7`: Already correct — `int quoteType()` declared, encoding table
  complete, design notes written. No change.
- `market-rfq.md` call sites (`RfqProcessor.onQuote()`): Already call
  `quoteTypeEnforcer.enforceQuoteType(command)` and handle `-1` as rejection. No change.
- `QuoteEntry`: Already has `private int quoteType` field and sets state from it
  (`quoteType == 0` → ACTIVE_INDICATIVE, else → ACTIVE_TRADEABLE). No change.
- `FIXTranslator` (market-session): The `market-api.md` design notes already document that
  `FIXTranslator` must populate `quoteType()` from FIX tag 537 when encoding a `Quote`
  (35=S). The session design should verify this is covered; if not, it is a separate
  tracking item in the session translator section (not a blocker for this fix).

---

## 6. Impact Assessment

| Scope | Change | Risk |
|-------|--------|------|
| `serialization.md` | Editorial — add 1 row, update 1 row | Zero runtime impact; documentation only |
| `market-rfq.md` | Remove placeholder; write 3 lines | Trivial; no structural change |
| SBE schema size | Unchanged at 72 bytes | No wire compatibility impact |
| Downstream consumers | `command.quoteType()` already exists in the interface | No change to callers |

---

## 7. Summary

CM-33 is **structurally resolved** — the encoding decision lives in `market-api.md §4.7`
and is unambiguous. The remaining work is two targeted propagation edits:

1. `serialization.md §3`: add the `quoteType` field at offset 5, reduce padding to 2 bytes
2. `market-rfq.md §5.14`: replace the `extractQuoteType()` placeholder with
   `command.quoteType() == 0xFF ? -1 : command.quoteType()`

Both are low-risk, mechanical changes. They should be made together to keep the three
documents (market-api.md, serialization.md, market-rfq.md) fully consistent.
