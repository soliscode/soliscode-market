# Tech Review: Module Dependency — 2026-04-04

> Reviewer: .ai/agents/tech-review/module-dependency-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

1. **[market-admin, constitution vs. graph mismatch]** The constitution (§4 Exception) states `market-admin` depends on `market-api` and `market-app` for DI wiring. The module dependency graph in `build-and-test.md` shows `market-admin --> market-api` and `market-admin --> market-transport` only — no `market-app` edge. Recommended fix: update the constitution to say "depends on `market-api` and `market-transport`."

2. **[market-matching / market-transport, duplicated Mutable POJO class definitions]** `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, and `MutablePriceReference` are defined in **both** `market-matching` and `market-transport`. This creates a duplicate class problem at runtime. Recommended fix: designate `market-transport` as the canonical location. Remove from `market-matching`, have `market-matching` reference them via interfaces from `market-api`.

3. **[market-session, Chronicle Queue as a compile-time dependency]** `market-session.md` §1 says "Chronicle Queue is a runtime dependency" but `EventLogCatchUpReader` uses `ExcerptTailer` at source level — this is a compile-scope dependency. Recommended fix: acknowledge as a compile-scope dependency with an explicit documented exception analogous to ADR 010, or move `EventLogCatchUpReader` to `market-transport`.

4. **[market-session-tests.md, cross-module class reference]** Integration tests use `MutableMatchingEvent` from `market-matching` — undocumented test-scope coupling. Recommended fix: document the test-scope dependency or use `market-api` interface stubs.

5. **[market-audit, JDBC scope clarity]** `JdbcAuditEventLogWatermark` and `JdbcTradeRecordWriter` use JDBC types. If `JdbcTemplate` (Spring) is used, this violates annotation-free constraint. Recommended fix: clarify in `market-audit.md` whether raw `java.sql` only or `JdbcTemplate`.

---

## Module Dependency Matrix

| Module | Declared Compile Dependencies | Allowed? |
|--------|-------------------------------|----------|
| `market-api` | None | Correct |
| `market-transport` | `market-api` | Correct |
| `market-session` | `market-api`; QuickFIX/J; Chronicle Queue (see Condition 3) | Needs documented exception |
| `market-sequencer` | `market-api`, `market-transport` | Correct — ADR 010 |
| `market-matching` | `market-api`; Chronicle Queue (optional/runtime); jetcd (optional/runtime) | Correct |
| `market-rfq` | `market-api` | Correct |
| `market-marketdata` | `market-api`; QuickFIX/J (runtime); Chronicle Queue (runtime); Aeron (runtime) | Correct |
| `market-audit` | `market-api`; java.sql (see Condition 5) | Needs clarity |
| `market-admin` | `market-api`, `market-transport`, Spring Boot Starter, QuickFIX/J | Constitution text inconsistency (Condition 1) |
| `market-app` | All other modules | Correct |

No circular dependencies found.

---

## Layer Isolation Assessment

- **Session → Sequencer:** Enforced via `Transport<MatchingCommand, MatchingEvent>` from `market-api`
- **Sequencer → Matching:** Enforced via `SequencerLogTransport` in `market-transport`
- **Matching → Market Data:** Enforced via `Transport<BookChanged, Void>` interface
- **Matching → Audit:** Enforced via `Transport<MatchingEvent, Void>`
- **Session ↔ Matching:** Enforced. No direct compile dependency
- **RFQ ↔ Matching:** Enforced. No direct compile dependency
- **Admin ↔ Business-logic:** Enforced via `AdminTransport` in `market-transport`

---

## Annotation Audit

| Module | Finding |
|--------|---------|
| `market-session` | Annotation-free confirmed |
| `market-matching` | Annotation-free confirmed |
| `market-rfq` | Annotation-free confirmed |
| `market-marketdata` | Annotation-free confirmed |
| `market-audit` | Annotation-free confirmed |
| `market-sequencer` | Annotation-free confirmed |
| `market-admin` | Documented exception: `AdminRestController` carries `@RestController`. All other classes are POJOs |
| `market-api` | No annotations. Purely JDK-based |

---

## Shared Data Store Ownership

| Store | Owner | Isolation |
|-------|-------|-----------|
| `OrderContextStore` | `market-session` | Correctly isolated — matching never holds a reference |
| `ClOrdIdRegistry` | `market-session` (secondary index in `OrderContextStore`) | Correctly isolated |
| `ParticipantRegistry` | `market-session` | Correctly isolated — session-only concern |
| `InstrumentRegistry` | `market-session` | Correctly isolated — each layer has own instrument config view |
| `InstrumentStateStore` | `market-matching` | Correctly isolated — session reads snapshot via separate `SessionTradingStateCache` |
| `DepthCacheStore` | `market-marketdata` | Correctly isolated |

---

## Library Placement Audit

| Library | Expected Module(s) | Actual | Match? |
|---------|-------------------|--------|--------|
| QuickFIX/J | `market-session` | `market-session`, `market-admin` | Correct (admin use documented) |
| Chronicle Queue | `market-transport`, `market-sequencer` | + `market-matching` (optional), `market-session` (Condition 3) | `market-session` needs exception |
| JCTools | `market-transport`, `market-matching` | Correct | Yes |
| Agrona | `market-api`, `market-matching` | + `market-session`, `market-marketdata` (transitive) | Acceptable |
| SBE | `market-transport` | Correct | Yes |
| Spring Boot | `market-app` only | + `market-admin` (documented exception) | Acceptable |
| Flyway | `market-app` | Correct | Yes |
| Micrometer | `market-app` | Correct | Yes |
| jetcd | `market-matching` | + `market-rfq` via `LeaseManager` injection | Needs documentation |
| Aeron | `market-transport` | Correct | Yes |

---

## Design-Level Recommendations

1. **Resolve Mutable POJO duplication (Condition 2 — highest priority):** Move all four classes to `market-transport.inprocess` as the canonical location. Remove from `market-matching`. Update both module designs and test designs consistently.

2. **Document Chronicle Queue compile dependency in `market-session` (Condition 3):** Add an inline design note analogous to ADR 010. Consider whether `EventLogCatchUpReader` should move to `market-transport`.

3. **Reconcile constitution's `market-admin` exception text (Condition 1):** Update to read "depends on `market-api` and `market-transport`."

4. **Document jetcd injection path for `market-rfq` (Library Audit):** Clarify that `market-rfq` never directly references `EtcdLeaseManager` — `market-app` injects `LeaseManager` interface.

5. **Clarify JDBC scope in `market-audit` (Condition 5):** Specify raw `java.sql` only or `JdbcTemplate`.
