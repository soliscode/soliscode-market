# Feature Implementation Design: 031 — Configuration Service

> Source: [docs/system-design/system/decisions/015-config-service.md](../../system-design/system/decisions/015-config-service.md)
> Status: Design complete; phased implementation plan below.

---

## Summary

Implement the three-service runtime configuration architecture from ADR 015 — `SystemConfigService` (typed scalars), `MembershipService` (firms/sessions/accounts), `InstrumentService` (CRUD + operator halt) — on shared infrastructure (sequencer command log propagation, dual-write durability when JDBC-sourced, ingress-only validation, three-role authorization, command-log audit). Replaces the narrow `ConfigProvider` and the startup-only `FirmRegistry` / `AccountRegistry` / `InstrumentRegistry` with a unified runtime-mutable facade. `MarketProperties` remains the static baseline.

This is a **cross-cutting architectural change** — it touches `market-api` (interfaces), `market-app` (wiring, Spring beans, REST endpoints), `market-matching` (command handlers, `InstrumentStateStore`), `market-session` (validator migrations, state reads), and potentially every module that currently reads static `MarketProperties` values.

The implementation is split into **six phases** sized to ship independently; each phase leaves the system green and production-usable.

---

## Affected Modules

| Module | Change type | Reason |
|--------|-------------|--------|
| `market-api` | New interfaces + records | `SystemConfigService`, `MembershipService`, `InstrumentService`, `ConfigKey<T>`, `Mutability`, `TakesEffect`, `Validator<T>`, `ConfigSnapshot`, `InstrumentStateStore`, entity records (Firm, Session, Account, Instrument, update DTOs), event listener interfaces |
| `market-app` | New Spring configs + @Bean wiring + REST endpoints | `SystemConfigServiceImpl`, `MembershipServiceImpl`, `InstrumentServiceImpl`, admin REST controllers, role-based auth filter extensions, JDBC write-through beans |
| `market-matching` | New command handlers + state store | Handlers for every new command type on the sequencer log; `InstrumentStateStore` dual-write path shared with TradingScheduler |
| `market-session` | Migrate config reads | `LimitResolver`, `PreTradeValidator`, `MarketAcceptor` switch from `MarketProperties` / `ConfigProvider` reads to `SystemConfigService.get(KEY)`; `FirmRegistry` / `AccountRegistry` become read sides of `MembershipService` |
| `market-transport` | SBE schema additions | New command templates for `CREATE_FIRM`, `UPDATE_FIRM`, `SUSPEND_FIRM`, `ADD_SESSION`, etc. — Topology B/C needs wire-format encoding |
| `market-rfq` | Minor — read per-instrument RFQ dealer list via `InstrumentService` | Today reads from `MarketProperties.instruments`; migrate to `InstrumentService.findInstrument(id).rfq().dealers()` |
| `market-audit` | New async projector | Optional `ConfigAuditProjector` reads the command log and writes rows to `config_audit` DB table (JDBC deployments only) |

No changes to `market-sequencer` (commands are opaque SBE blobs it sequences; the new command types are just more entries on the log).

---

## SBE Wire Format Additions

The command log protocol gains the following template IDs (Topology B/C only):

| Template ID | Command | Direction |
|-------------|---------|-----------|
| (TBD) | `UPDATE_CONFIG` | session/admin → matching (generalize existing) |
| (TBD) | `RESET_CONFIG` | session/admin → matching |
| (TBD) | `CREATE_FIRM` | session/admin → matching |
| (TBD) | `UPDATE_FIRM` | session/admin → matching |
| (TBD) | `SUSPEND_FIRM` | session/admin → matching |
| (TBD) | `RESUME_FIRM` | session/admin → matching |
| (TBD) | `ADD_SESSION` | session/admin → matching |
| (TBD) | `UPDATE_SESSION` | session/admin → matching |
| (TBD) | `REMOVE_SESSION` | session/admin → matching |
| (TBD) | `CREATE_ACCOUNT` | session/admin → matching |
| (TBD) | `UPDATE_ACCOUNT` | session/admin → matching |
| (TBD) | `CLOSE_ACCOUNT` | session/admin → matching |
| (TBD) | `LIST_INSTRUMENT` | session/admin → matching |
| (TBD) | `UPDATE_INSTRUMENT` | session/admin → matching |
| (TBD) | `DELIST_INSTRUMENT` | session/admin → matching |
| (TBD) | `HALT_INSTRUMENT` | session/admin → matching |
| (TBD) | `RESUME_INSTRUMENT` | session/admin → matching |

All commands include a common envelope — `principal` (string, 128 bytes), `reason` (string, 256 bytes), `wallClockNanos` (int64), `sequenceNumber` (int64, assigned by sequencer), plus the operation-specific payload. Template IDs assigned during Phase 1 SBE codegen.

---

## Implementation Phases

Each phase ships independently: green tests, production-usable, documented progress entry, and does not require follow-up phases to function.

### Phase 1 — `SystemConfigService` V1 (foundation)

**Scope:**
- `ConfigKey<T>`, `Mutability`, `TakesEffect`, `Validator<T>`, `ConfigSnapshot`, `ValidationResult` types in `market-api`.
- `SystemConfigService` interface + `SystemConfigServiceImpl` in `market-app`.
- Initial typed-key catalog for a small set of already-mutable risk properties (e.g. `risk.max-order-notional`) — migrate from `ConfigProvider`.
- `UPDATE_CONFIG` command generalized (string key + typed payload; today it's `long`-only).
- `RESET_CONFIG` command.
- Command-log persistence path (Topology B/C, YAML source). Topology A stays ephemeral.
- Ingress validation.
- Admin REST endpoint `PUT /admin/config/{key}?value=X&reason=Y` with `VENUE_OPERATOR` / `RISK_ADMIN` role check (no per-firm admin yet).
- YAML values run through validators at startup — unified quality bar.
- Unit tests for typed-key binding, validation, listener fan-out, LIVE vs IMMUTABLE semantics.
- Integration test: Topology B two-process deployment, admin REST writes `risk.max-order-notional` on the primary, relay subscriber-side consumer sees the new value within the acceptable propagation window.

**Non-scope:** `DEFERRED_TO_SCHEDULED_EVENT`, JDBC source dual-write, `FIRM_ADMIN(firmId)`, JMX, audit projector.

**Risk:** medium. New interfaces in `market-api`; migration of `LimitResolver` from `ConfigProvider`. Biggest risk is the typed-key-constant discovery across modules (where does each constant live, who owns the schema registry).

**Estimated footprint:** 15–25 new files, ~1500 lines production, ~500 lines tests.

### Phase 2 — Cross-process admin broadcast + role model + consumer migration (resized 2026-04-22)

Phase 2 was resized mid-implementation: the original scope (JDBC dual-write + audit projector + role model) combined three cross-cutting concerns at a moment when the generic admin-command cross-process pipeline didn't yet exist (the Phase 1 note "UPDATE_CONFIG already flows through the sequencer" turned out to be true only in Topology A's in-process lambda — SBE's 32-byte AdminCommand template has no `configKey` field, there's no `SocketAdminTransport`, no command-log appender for admin frames, and no matching-side consumer). Path B was chosen to build that generic cross-process plumbing as part of Phase 2 so future admin commands (bust, halt, participant mutations) can reuse it. JDBC dual-write + audit projector moved to Phase 3.

**Shipped in Phase 2:**
- Dedicated `AdminBroadcastChannel` Chronicle Queue pipeline (primary writes, non-primary processes tail) at `market.admin.broadcast.log-path`. Separate from the sequencer command log — see progress.md §Feature 031 Phase 2 for the framing-compatibility rationale.
- `AdminBroadcastFrame` custom binary codec — supports LONG / INTEGER / BOOLEAN / STRING / ENUM / ABSENT typed entries, principal + roles + reason envelope, commandType discriminator for future admin command families.
- `CommandLogSystemConfigService` primary-side wrapper + `ConfigBroadcastTailer` daemon (applies inbound records to the relay-side overlay with `ChangeSource.REPLAY`).
- `ConfigRole` three-role model (`VENUE_OPERATOR` / `RISK_ADMIN` / `FIRM_ADMIN(firmId)`) — `FIRM_ADMIN` parameterization fully implemented (test-only exercise since no FIRM_ADMIN-requiring keys exist until Phase 4).
- `ConfigKey<T>` extended with `requiredRole`; `SystemConfigService` extended with `applyAll` + `catalog()`.
- `ConfigKeyCatalog` + `ConfigKeyRegistrar` — explicit aggregation across modules (no classpath scan); duplicate-name detection at context init.
- `AdminAuthFilter` extended to attach `Principal` to the servlet request; `AdminRest` YAML schema gains `principalName` + `roles` for the API-key identity.
- New `PUT/DELETE /admin/config/{key}` JSON endpoint on `AdminConfigRestController` calling `SystemConfigService` directly; the legacy `PUT /admin/config/{key}?value=X` query-param path stays for backwards compat.
- `MarketConfigValidator` — new `validateTypedConfigKeys` method iterates the catalog and runs every validator against the baseline snapshot at startup (one quality bar for YAML-sourced values and runtime mutations).
- `RiskConfigReloader` migrated onto `SystemConfigService.set(...)`; `RiskKeys` extended to cover all 8 `LimitType` values.
- `SystemConfigServiceB2ITest` — two-context Topology B integration test proves primary→relay propagation via the broadcast channel.

**Non-scope (moved to Phase 3):** JDBC source dual-write path, `ConfigAuditProjector`, `LimitResolver` migration, multi-user credentials via `credentialsPath`, removal of the `ConfigProvider` legacy bridge.

**Risk:** medium. Generic cross-process admin pipeline is new infrastructure; nested-record binding in Spring Boot needed a `@Value` workaround for the broadcast config properties. No regressions in Phase 1 or Feature 026 system tests.

**Estimated footprint:** ~20 new files, ~2800 lines production, ~1100 lines tests. (Exceeded original estimate because Path B built the generic broadcast channel + codec + tailer rather than extending existing plumbing.)

### Phase 3 — JDBC dual-write + audit projector + `LimitResolver` migration (moved from Phase 2)

**Scope (moved from original Phase 2):**
- JDBC source dual-write path. REST-handling process issues an async SQL `UPDATE` to the config tables the baseline was loaded from.
- `ConfigAuditProjector` bean (conditional on JDBC source) — reads committed broadcast log entries, writes rows to the `config_audit` table.
- Migrate `LimitResolver` onto `SystemConfigService.get(KEY)`; remove the `ConfigProvider` bridge (at least for migrated keys). Touches ~8 existing test classes that directly mock `ConfigProvider`.
- Multi-user credentials via `credentialsPath` (replaces the single API-key + role list from Phase 2).

**Non-scope:** Other two services still unbuilt.

**Risk:** low–medium. Pure add on top of Phase 2 infrastructure.

### Phase 3b — `MembershipService` V1 (firms + accounts, no sessions)

**Scope:**
- `MembershipService` interface in `market-api`.
- `Firm`, `Account`, update DTOs, event listener interfaces in `market-api`.
- `MembershipServiceImpl` + Spring wiring in `market-app`.
- Commands: `CREATE_FIRM`, `UPDATE_FIRM`, `SUSPEND_FIRM`, `RESUME_FIRM`, `CREATE_ACCOUNT`, `UPDATE_ACCOUNT`, `CLOSE_ACCOUNT`.
- Migrate existing `FirmRegistry` and `AccountRegistry` to be read sides of the service.
- Fold `ParticipantSuspensionRegistry` into `Firm.suspended`. Remove the class.
- Fold `AccountRiskConfigRegistry` into `Account` fields. Remove the class.
- Admin REST endpoints: `POST /admin/firms`, `PATCH /admin/firms/{id}`, `POST /admin/firms/{id}/suspend`, ..., `POST /admin/accounts`, etc.
- System tests: create a firm + account via REST, place an order against it, suspend the firm, next order rejected.

**Non-scope:** session mutations (Phase 4). Sessions still come from static YAML at startup.

**Risk:** medium–high. Suspension state wiring touches drop-copy, kill-switch, risk subsystem. Account risk fields entangled with `LimitResolver`.

**Estimated footprint:** 20–30 new files + migration of ~6 existing; ~2500 lines production, ~800 lines tests.

### Phase 4 — `MembershipService` session mutations

**Scope:**
- Commands: `ADD_SESSION`, `UPDATE_SESSION`, `REMOVE_SESSION`.
- `MarketAcceptor` gains dynamic session register/unregister (QFJ `DynamicAcceptorSessions` equivalent — may require upstream QFJ feature gap analysis).
- Admin REST endpoints for session CRUD.
- Integration test: add a session via REST, new FIX client connects with the new CompId, existing sessions unaffected.

**Non-scope:** Instruments.

**Risk:** high. QFJ's session registration at runtime is not a well-trodden path. Possible we need to use the QFJ `DynamicAcceptorSessions` plugin or fall back to "restart the acceptor with updated settings" semantics. Scoping decision required during implementation.

**Estimated footprint:** 6–10 new files + acceptor changes; ~1000 lines production, ~400 lines tests. Actual cost depends on QFJ constraints.

### Phase 5 — `InstrumentService` + `InstrumentStateStore`

**Scope:**
- `InstrumentService` interface + impl in `market-app`.
- `Instrument`, update DTOs, event listener interfaces in `market-api`.
- `InstrumentStateStore` in `market-api` (centralizes trading-state per instrument).
- Commands: `LIST_INSTRUMENT`, `UPDATE_INSTRUMENT`, `DELIST_INSTRUMENT`, `HALT_INSTRUMENT`, `RESUME_INSTRUMENT`.
- Refactor `TradingScheduler` to write state transitions through `InstrumentStateStore`.
- Migrate `InstrumentRegistry` to be the read side of the service.
- Pre-allocation logic for `LIST_INSTRUMENT` — allocates `DepthCacheEntry`, registers with matching thread pool, reserves price-band slot.
- Admin REST endpoints for CRUD + halt/resume.
- System tests: operator-triggered halt via REST rejects next order with correct reason; `LIST_INSTRUMENT` allows orders against the new instrument within one trading-state-event propagation window.

**Non-scope:** corporate actions, shard re-assignment, instrument groups.

**Risk:** high. `LIST_INSTRUMENT` requires allocating book state in a live matching thread pool — must design carefully to avoid GC pressure on the hot path. `DELIST_INSTRUMENT` with resting orders requires cancel-all semantics.

**Estimated footprint:** 25–35 new files + refactor of matching-thread-pool and TradingScheduler; ~3000 lines production, ~1000 lines tests.

### Phase 6 — Admin FIX + JMX + operator UX polish

**Scope:**
- Admin FIX message types for all three services' operations (mirror REST).
- JMX MBeans for operations that predate REST (legacy tooling support).
- Enhanced admin REST: list endpoints, filter/search, paging, structured error responses.
- `DEFERRED_TO_SCHEDULED_EVENT` mutability implementation (when a property needs it — probably `eod.admin-cut-time` as the driving case).
- Observability: Micrometer counters for config changes per key, rejection rate, propagation lag.

**Non-scope:** any new capability from phases 1–5.

**Risk:** low. Additive features on top of a stable foundation.

**Estimated footprint:** 15–20 new files, ~1500 lines production, ~500 lines tests.

---

## Phase Dependencies

```
Phase 1 (SystemConfigService)
  ├── Phase 2 (JDBC + audit + roles) ─┐
  ├── Phase 3 (Participant firms/accounts) ─┐
  │    └── Phase 4 (Participant sessions) ─┤
  ├── Phase 5 (Instruments) ──────────────┤
  └────────────────────────────────────────┤
                                           └── Phase 6 (Admin FIX/JMX + polish)
```

Phases 2, 3, 5 can run in parallel after Phase 1. Phase 4 depends on Phase 3 (sessions depend on firms). Phase 6 depends on all the others.

---

## Shared Implementation Concerns

### Typed-key catalog ownership

Each module declares its own typed keys in a module-local `public final class XYZKeys` with constants, e.g.:

```java
// market-session
public final class RiskKeys {
    public static final ConfigKey<Long> MAX_ORDER_NOTIONAL =
        new ConfigKey<>("market.risk.max-order-notional", Long.class,
            10_000_000L, LIVE, PER_ORDER, RiskValidators::notionalRange);
    // ...
}
```

`SystemConfigService.catalog()` returns the union of all discovered key constants (via Spring component-scan of `@ConfigKeyRegistry`-annotated classes). The admin UI calls `catalog()` to populate autocomplete and validate operator input.

### Listener-registration lifecycle

Listeners registered via `service.onChange(KEY, listener)` live for the life of the process — no explicit deregister. Components that register listeners are Spring singletons; when the context shuts down, the service drops its internal map. For transient listeners (test code), the service exposes a `LifecycleToken` returned by `onChange` whose `close()` method removes the listener.

### Replay ordering + snapshot interaction

On matching-process crash recovery:
1. Load latest snapshot (matching-engine state).
2. Replay command log from snapshot position.
3. The replay processes both trading commands (NewOrderSingle etc.) AND config commands (UPDATE_CONFIG etc.) in order.
4. Config commands apply to the `SystemConfigService`/`MembershipService`/`InstrumentService` overlays as they're encountered; listeners fire during replay (they must be idempotent).

This is why **listeners must be fast and idempotent** — they run during replay, potentially on tens of thousands of log entries, on the replay thread. A slow listener turns a fast recovery into a multi-minute startup.

### Bootstrap ordering

On cold startup (no snapshot):
1. Spring binds `MarketProperties` from YAML or JDBC.
2. All three services initialize their overlays from `MarketProperties`.
3. Any validators run against the bound state — FATAL on failure (startup quality gate).
4. Services register their listeners with components that need change events.
5. The sequencer starts.
6. The first `UPDATE_CONFIG` / entity command on the log is processed normally.

### Testing strategy

- **Unit**: per-service unit tests using `InMemoryConfigProvider`-equivalent implementations; no Spring context.
- **Integration**: component-level tests that wire a service + a capturing listener + a test-issued command, asserting listener-side effects.
- **System (Topology A)**: in-process end-to-end covering REST ingress + service + matching-side effect. Existing topology-a-admin-rest profile is a good base.
- **System (Topology B/C)**: the `TopologyBRelaySystemTest` harness from Phase E2a is the natural place for cross-process propagation tests — admin REST on primary, assertion on relay.

---

## Open Implementation Questions

Not blockers for starting Phase 1, but worth flagging:

1. **Snapshot format for the three services.** Services participate in the matching-engine snapshot — when a snapshot is written, the overlay state is included. Format TBD during Phase 1 implementation. Likely SBE record per service with key/value or entity arrays.
2. **`DynamicAcceptorSessions` in QFJ.** Phase 4 depends on being able to register/unregister FIX sessions at runtime. If QFJ's support is insufficient, Phase 4 falls back to "acceptor restart with updated settings" which is a degraded UX but still functional.
3. **`LIST_INSTRUMENT` allocation on the hot path.** Allocating a new `DepthCacheEntry` + matching-thread-pool slot needs to happen somewhere. Options: pre-allocate at startup with a reserved pool of free slots, or allocate on `LIST_INSTRUMENT` (violates N-03 but only during listing). Phase 5 decision.
4. **Back-compat for existing `ConfigProvider` callers.** `LimitResolver` and `AccountRiskConfigRegistry` currently use `ConfigProvider`. Phase 1 migrates them; the old `ConfigProvider` interface may stay briefly as a delegate to `SystemConfigService` for anything we miss, then be removed in Phase 3.
5. **Granularity of `CREATE_FIRM` / `UPDATE_FIRM` vs. splitting into smaller commands.** E.g., does changing SMP flag go through `UPDATE_FIRM(firmId, {smpEnabled=true})` or a dedicated `SET_FIRM_SMP(firmId, true)` command? Leaning toward the coarser option (`UPDATE_FIRM` with a partial update DTO) for simplicity. Confirm during Phase 3 implementation.

---

## Status

- ADR 015 (system design) — **complete** (2026-04-21).
- This implementation design — **complete** (2026-04-21).
- Phase 1 — not started.
- Phases 2–6 — not started.

Updates to this document as phases land; progress entries in [docs/progress.md](../../progress.md) per phase completion.
