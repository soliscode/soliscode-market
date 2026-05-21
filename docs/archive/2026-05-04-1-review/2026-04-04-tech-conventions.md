# Tech Review: Convention Compliance — 2026-04-04

> Reviewer: .ai/agents/tech-review/convention-compliance-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **`MutableMatchingCommand` et al — dual-module assignment:** Conventions doc assigns all four Mutable* POJOs to `market-matching`. `market-transport.md` also declares and implements them in `com.soliscode.market.transport.inprocess`. Violates "no two classes in different modules share the same simple name" rule. Resolution: designate one canonical home and update the other.

2. **`AdminCommandHandler` — module assignment inconsistency:** `market-admin.md` says "defined in `market-transport`". Every other document places it in `market-api`. Recommended fix: correct `market-admin.md` to say "defined in `market-api`".

3. **`ObjectPool<OrderState>` vs `OrderStatePool`:** Allocation contract appendix uses generic `ObjectPool<OrderState>`. All module and feature designs use the concrete class name `OrderStatePool`. Recommended fix: change appendix to `OrderStatePool`.

4. **`market.transport.in-process.queue-capacity` vs `market.transport.inbound-queue-capacity`:** `market-transport.md` uses `in-process.queue-capacity`. All other docs use `inbound-queue-capacity`. Recommended fix: align `market-transport.md` to majority convention.

5. **`market.session.outbound-queue-size` undocumented:** Referenced in `010-observability.md` but not defined in config schema or `MarketProperties`. Recommended fix: add to schema or correct the reference.

6. **Feature 028 new classes absent from module designs and conventions doc:** `NanosecondClock`, `AuditRejectionNotification`, `CancelReasonCode`, `NanotimeAnchorClock`, `AuditRecordWriter`, `AuditOrderEvent`, `MutableAuditRejection` etc. not propagated to `java-conventions.md` §2 or module class inventories.

7. **Feature 029 `market-eod` module not in `build-and-test.md` or `java-conventions.md`:** Module graph missing `market-eod`. `SequencerInjectionPort` and `InjectionResult` absent from `market-api.md`.

8. **`dequeuPool` typo in `market-matching.md`:** Line 172, `ClobMatchingEngine` constructor parameter. Should be `dequePool`.

---

## Naming Audit

**Classes checked:** ~120 named classes across 11 modules plus feature designs.
**Compliance rate:** ~98%.

**Violations:**
- Dual definition of Mutable* POJOs across `market-matching` and `market-transport` (Condition 1)
- `AdminCommandHandler` module attribution inconsistency (Condition 2)
- `dequeuPool` typo (Condition 8)

**Interface naming:** All follow no-`I`-prefix convention. No violations.
**Enum naming:** All follow UPPER_SNAKE_CASE. No violations.

---

## Data Structure Audit

| Use Case | Mandated Structure | Compliance |
|----------|-------------------|-----------|
| Bid/ask price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` | Compliant |
| Order state by orderId | `LongHashMap<OrderState>` (Agrona) | Compliant |
| OrderContext by orderId | `LongObjectHashMap<OrderContext>` (Agrona) | Compliant |
| Depth cache | `Int2ObjectHashMap<DepthCacheEntry>` (Agrona) | Compliant |
| Account registry | `Object2IntHashMap<String>` (Agrona) | Compliant |
| RFQ registry | `LongHashMap<RfqProcessor>` | Compliant |
| GTD expiry queue | `PriorityQueue<(expireAt, orderId, sessionId)>` | Compliant |

One note: `ObjectPool<OrderState>` in appendix should be `OrderStatePool` (Condition 3).

---

## Error Code Audit

- `OrdRejReason` values used consistently across feature designs (no centralized error model exists — §4 marked "Not yet documented")
- `CancelReasonCode` enum (Feature 028): 12 values, consistently defined in one place
- `AdminResponse.status` codes 0-7: consistently applied across all references
- Exception classes: `PoolExhaustedException` follows `*Exception` convention

---

## Config Key Audit

- All major config key areas (`market.topology`, `market.transport.type`, `market.matching.*`, `market.rfq.*`, `market.admin.*`) are consistent across documents
- **Condition 4:** `market.transport.in-process.queue-capacity` vs `market.transport.inbound-queue-capacity` split
- **Condition 5:** `market.session.outbound-queue-size` undocumented
- Default values consistent between YAML examples and config tables

---

## Pattern Compliance

- **Spring confinement:** All domain modules annotation-free. One documented exception: `AdminRestController` in `market-admin`.
- **Logging:** SLF4J + Log4j2 async consistently across all modules.
- **Testing:** JUnit 5 + AssertJ + Mockito consistently. JMH confined to `market-matching`.
- **Constructor injection:** All classes use constructor injection. No field injection found.
- **Public API via interfaces:** All cross-module contracts are interfaces in `market-api`. Compliant.

---

## Design-Level Recommendations

1. **Resolve Mutable POJO dual-module ownership (Condition 1):** `market-transport` is the correct canonical home (it implements `InProcessTransport` which uses them). Update conventions doc.

2. **Correct `AdminCommandHandler` attribution (Condition 2):** Change `market-admin.md` from "defined in `market-transport`" to "defined in `market-api`".

3. **Replace `ObjectPool<OrderState>` with `OrderStatePool` in appendix (Condition 3).**

4. **Align queue capacity config keys (Condition 4):** Update `market-transport.md` to use `market.transport.inbound-queue-capacity`.

5. **Resolve `market.session.outbound-queue-size` (Condition 5):** Add to config schema or correct observability reference.

6. **Propagate Feature 028/029 classes (Conditions 6, 7):** Update `java-conventions.md`, module class inventories, and `build-and-test.md` module graph.

7. **Fix `dequeuPool` typo (Condition 8).**
