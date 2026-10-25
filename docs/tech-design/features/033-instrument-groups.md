# Feature 033 — Instrument Groups: Implementation Design

> Source: [docs/system-design/features/033-instrument-groups/](../../system-design/features/033-instrument-groups/_index.md)
> Cross-cutting decisions: [ADR 016](../../system-design/system/decisions/016-instrument-groups.md)
> Status: Tech-design draft (2026-04-30)

---

## Summary

Feature 033 introduces a venue-wide `InstrumentGroup` entity, an `InstrumentGroupService` that follows the Phase 5 `InstrumentService` pattern verbatim, and an `InstrumentEffectiveConfigResolver` that exposes per-instrument resolved values to all consumers (RFQ, matching, scheduler, risk, price-band, session-eligibility) via a lock-free, allocation-free hot-path API. Cross-process propagation reuses the existing Chronicle-Queue-backed `AdminBroadcastChannel` (Feature 031 Phase 2) — no new transport, no new persistence story, no new HA model.

The implementation lands in five modules, with the bulk of the new code concentrated in `market-api` (interfaces and the in-memory service) and `market-app` (Spring wiring and YAML binding). One field (`groupId`) is added to the existing `Instrument` record. Three new wire values (66, 67, 68) extend `AdminCommandType`; reassignment reuses the existing `UPDATE_INSTRUMENT` (61) command. No SBE schema changes — `AdminBroadcastFrame` already carries variable-length JSON entities for Phase 5 instrument commands and accommodates groups identically.

The risk-limit field on `InstrumentGroup` is declared as a typed shape but its sub-fields land when F-018 stabilizes; v1 ships with a placeholder `RiskLimitsConfig` record so the resolver and consumer wiring are exercised end-to-end.

---

## 1. Module Impact

| Module | Changes | New Classes / Interfaces |
|--------|---------|------------------------|
| `market-api` | New domain types, service interface, in-memory implementation | `InstrumentGroup`, `GroupableField`, `InstrumentEffectiveConfig`, `RiskLimitsConfig` (placeholder), `NewGroupRequest`, `GroupUpdate`, `InstrumentGroupCatalog`, `InstrumentGroupService`, `InMemoryInstrumentGroupService`, `InstrumentEffectiveConfigResolver`, listener interfaces (`GroupCreatedListener`, `GroupUpdatedListener`, `GroupDeletedListener`, `EffectiveConfigChangeListener`) |
| `market-api` | `Instrument` record gains a `groupId` field; `withGroupId(String)` wither for reassignment via `UPDATE_INSTRUMENT` | — |
| `market-api` | `AdminCommandType` adds `CREATE_INSTRUMENT_GROUP(66)`, `UPDATE_INSTRUMENT_GROUP(67)`, `DELETE_INSTRUMENT_GROUP(68)` | — |
| `market-admin` | New REST controller for group CRUD; FIX translator extension; JMX MBean for read-only group introspection | `AdminInstrumentGroupRestController`, `InstrumentGroupMBean` |
| `market-admin` | `AdminFIXTranslator` learns wire values 66/67/68 (same UserRequest 35=BE shape used for typed config commands) | — |
| `market-app` | YAML binding under `market.instrument-groups`; Spring config wiring `InstrumentGroupService` + `InstrumentEffectiveConfigResolver`; `MarketConfigValidator` group validations; topology-A/B/C plumbing | `MarketProperties.InstrumentGroups`, `InstrumentGroupConfiguration`, `JdbcInstrumentGroupCatalog` (B/C JDBC source), `InstrumentGroupBroadcastTailer` (B/C consumer), `InstrumentGroupJdbcDualWriter` (B/C JDBC-source dual-write) |
| `market-rfq` | `RfqWindowStrategy` and `RfqEngine` consume `InstrumentEffectiveConfigResolver.effectiveValue(id, RFQ_QUOTE_WINDOW)` and `RFQ_DEALERS` instead of reading `Instrument` overrides directly | — |
| `market-matching` | `PriceBandValidator` consumes resolver for price-band parameters; matching reads `tradingScheduleEffective(id)` for any per-instrument schedule lookups | — |
| `market-session` | `PreTradeValidator` rate-limit / risk lookups consume resolver for `RISK_LIMITS`; session accept-filter consumes `SESSION_TYPE_ELIGIBILITY` | — |
| `market-transport` | No changes — `AdminBroadcastFrame.TypeTag.ENTITY_JSON` already accommodates group payloads | — |
| `market-system-tests` | New B/C integration test for cross-process propagation; new C system test for distributed RFQ engines | `InstrumentGroupBroadcastB2ITest`, `InstrumentGroupTopologyCSystemTest` |

The single hot field added to `Instrument` (`groupId`) is `String` rather than `int` to match the human-readable group IDs used throughout admin tooling and YAML; the resolver caches resolved values per-instrument so the string identity is never on the matching critical path.

---

## 2. API Changes

### `market-api`

| Type | Name | Change |
|------|------|--------|
| Record | `InstrumentGroup` | New. Fields: `String groupId`, `String name`, `@Nullable TradingScheduleConfig tradingSchedule`, `@Nullable Duration rfqQuoteWindow`, `@Nullable Set<String> rfqDealers`, `@Nullable PriceBandConfig priceBand`, `@Nullable RiskLimitsConfig riskLimits`, `@Nullable Set<TradingMode> sessionTypeEligibility`, `long createdAtNanos`, `long updatedAtNanos`. Compact constructor validates `groupId` non-blank and unique-character set (alnum + `_` + `-`). Withers for each nullable field. |
| Enum | `GroupableField<T>` | New typed-field enum (one per row of the closed group-able set). Each constant carries a `Class<T>` for the resolver's typed accessor. v1 constants: `TRADING_SCHEDULE`, `RFQ_QUOTE_WINDOW`, `RFQ_DEALERS`, `PRICE_BAND`, `RISK_LIMITS`, `SESSION_TYPE_ELIGIBILITY`. |
| Record | `InstrumentEffectiveConfig` | New. Fields: `int instrumentId`, `String groupId`, `TradingScheduleConfig tradingSchedule`, `Duration rfqQuoteWindow`, `Set<String> rfqDealers`, `PriceBandConfig priceBand`, `RiskLimitsConfig riskLimits`, `Set<TradingMode> sessionTypeEligibility`, `EnumMap<GroupableField<?>, ResolutionTier> sourceTier`. All fields non-null. Typed accessor `<T> T value(GroupableField<T>)` for hot-path readers. |
| Enum | `ResolutionTier` | New. Values: `INSTRUMENT`, `GROUP`, `VENUE`. Used in `InstrumentEffectiveConfig.sourceTier` for debug introspection. |
| Record | `RiskLimitsConfig` | New placeholder. Fields TBD by F-018; v1 ships with `@Nullable Long maxOrderNotional`, `@Nullable Long maxDailyNotional`, `@Nullable Integer maxOrderRate`. F-018 may extend without breaking the resolver contract. |
| Record | `NewGroupRequest` | New. Same shape as `InstrumentGroup` minus `createdAtNanos` and `updatedAtNanos`. |
| Record | `GroupUpdate` | New. Sparse update record: `@Nullable Optional<...>` per field where `Optional.empty()` means "clear the override" and `null` means "leave unchanged". Pattern matches the existing `FirmUpdate` / `AccountUpdate` / `InstrumentUpdate` shape. |
| Interface | `InstrumentGroupCatalog` | New. `Optional<InstrumentGroup> find(String groupId); Collection<InstrumentGroup> all(); Set<Integer> instrumentsInGroup(String groupId);` Mirrors `ConfigKeyCatalog`. |
| Interface | `InstrumentGroupService` | New. See §3 for full method set. Mirrors `InstrumentService` shape. |
| Class | `InMemoryInstrumentGroupService` | New. Backed by `ConcurrentHashMap<String, InstrumentGroup>` for groups and a derived `ConcurrentHashMap<String, Set<Integer>>` for group-to-instrument index (rebuilt incrementally on `InstrumentService.onInstrumentUpdated`). Listener dispatch fires synchronously on the caller thread per ADR 015 contract. |
| Class | `InstrumentEffectiveConfigResolver` | New. See §3 for the rebuild algorithm. Hot-path accessors are `final` methods marked with `@AllocationFree`. |
| Interface | `GroupCreatedListener` | New. `void onGroupCreated(InstrumentGroup group, ChangeSource source);` |
| Interface | `GroupUpdatedListener` | New. `void onGroupUpdated(InstrumentGroup oldGroup, InstrumentGroup newGroup, ChangeSource source);` |
| Interface | `GroupDeletedListener` | New. `void onGroupDeleted(InstrumentGroup group, ChangeSource source);` |
| Interface | `EffectiveConfigChangeListener` | New. `void onEffectiveConfigChanged(int instrumentId, GroupableField<?> field, Object oldValue, Object newValue, ChangeSource source);` Generic wildcard avoids per-listener-per-field method explosion; consumers cast based on `field` constant. |
| Record | `Instrument` | Modified. Adds `String groupId` field (non-null; `"DEFAULT"` when unassigned). Compact constructor validates non-blank. New wither `withGroupId(String, long timestampNanos)`. |
| Enum | `AdminCommandType` | Modified. Adds `CREATE_INSTRUMENT_GROUP(66, false, true, false)`, `UPDATE_INSTRUMENT_GROUP(67, false, true, false)`, `DELETE_INSTRUMENT_GROUP(68, false, true, false)`. All three are non-sequenced (Phase 5 admin-broadcast pattern), state-mutating, non-kill-switch. |
| Type | `TradingScheduleConfig` | Likely already exists in `market-api` (used by F-016). Reused as-is; if not yet a public type, lift from `MarketProperties.TradingSchedule`. |
| Type | `PriceBandConfig` | Likely already exists. Same lift-if-needed note. |

### `market-admin`

| Type | Name | Change |
|------|------|--------|
| Class | `AdminInstrumentGroupRestController` | New. Endpoints: `GET /admin/instrument-groups`, `GET /admin/instrument-groups/{groupId}`, `POST /admin/instrument-groups`, `PUT /admin/instrument-groups/{groupId}`, `DELETE /admin/instrument-groups/{groupId}`. Mirrors `AdminMembershipRestController`'s structure (`CompletableFuture` await with timeout, `translateFailure` mapping `IllegalArgumentException` → 400/404, `ConfigValidationException` → 403/422). |
| Class | `AdminFIXTranslator` | Modified. Adds wire-value 66/67/68 mappings to `fromUserRequestType`. Reuses the existing UserRequest 35=BE shape (Username = groupId, Password = JSON payload, Text = reason). |
| Class | `AdminFIXHandler` | Modified. The existing `handleConfigCommand` already handles UPDATE_CONFIG_TYPED / RESET_CONFIG_TYPED. Add a parallel `handleInstrumentGroupCommand` for the three new wire values, plumbed through `InstrumentGroupService`. |
| Class | `InstrumentGroupMBean` | New. Read-only JMX MBean for group introspection: `getGroupCount`, `getGroupSummary`, `findGroup(String)`, `getInstrumentsInGroup(String)`. Mirrors `MembershipMBean` and `SystemConfigMBean`. |

### `market-app`

| Type | Name | Change |
|------|------|--------|
| Record | `MarketProperties.InstrumentGroups` | New nested record. Fields: `String defaultGroupId` (default `"DEFAULT"`), `long propagationTimeoutMs` (default 5000), `List<InstrumentGroupYaml> groups`. `InstrumentGroupYaml` is a binding-friendly mirror of `InstrumentGroup` with `Duration`/`Set` types (Spring's binder handles these natively). |
| Class | `InstrumentGroupConfiguration` | New `@Configuration`. Beans: `InstrumentGroupService`, `InstrumentEffectiveConfigResolver`, the topology-specific catalog (in-memory for A; JDBC-backed for B/C with JDBC source); also wires the broadcast tailer for B/C. |
| Class | `MarketConfigValidator` | Modified. New validation pass: every group has unique `groupId`; every `instruments[].groupId` references a known group; every group's fields conform to the closed group-able set; `DEFAULT` group's values match venue defaults (WARN if not). |
| Class | `JdbcInstrumentGroupCatalog` | New (B/C JDBC source only). Loads `instrument_groups` table at startup; serves `find` / `all` / `instrumentsInGroup` from an in-memory snapshot rebuilt on broadcast tail. |
| Class | `InstrumentGroupBroadcastTailer` | New (B/C). Daemon thread reading `AdminBroadcastChannel` and dispatching CREATE / UPDATE / DELETE group commands plus UPDATE_INSTRUMENT-with-groupId-changed to the local `InstrumentGroupService` and `InstrumentEffectiveConfigResolver`. Mirrors `MembershipBroadcastTailer` and `ConfigBroadcastTailer`. |
| Class | `InstrumentGroupJdbcDualWriter` | New (B/C JDBC source only). On broadcast publish, also writes to `instrument_groups` and `instrument_group_audit` tables. Mirrors `MembershipJdbcDualWriter` and `ConfigJdbcDualWriter`. |
| SQL | Flyway migration `Vxxx__instrument_groups.sql` | New. Creates `instrument_groups` table (`group_id`, `name`, `trading_schedule_json`, `rfq_quote_window_seconds`, `rfq_dealers_json`, `price_band_json`, `risk_limits_json`, `session_type_eligibility_json`, `created_at_nanos`, `updated_at_nanos`, `version`) and `instrument_group_audit` table (or extend existing `config_audit` per ADR 016 open question). |

### `market-rfq`, `market-matching`, `market-session`

Read-only consumers. Existing `Instrument`-based lookups switch to `InstrumentEffectiveConfigResolver.effectiveValue(instrumentId, FIELD)`. No interface changes; this is a wiring change in each consumer's bean construction.

---

## 3. Implementation Details

### 3.1 `market-api` — `InstrumentGroupService` and resolver

#### `InstrumentGroupService`

```java
public interface InstrumentGroupService {
    // --- Group section ---
    Optional<InstrumentGroup> findGroup(String groupId);
    Collection<InstrumentGroup> allGroups();
    Set<Integer> instrumentsInGroup(String groupId);

    CompletableFuture<InstrumentGroup> createGroup(
            NewGroupRequest request, Principal who, String reason);
    CompletableFuture<InstrumentGroup> updateGroup(
            String groupId, GroupUpdate update, Principal who, String reason);
    CompletableFuture<Void> deleteGroup(
            String groupId, Principal who, String reason);

    // --- Catalog (read-only) ---
    InstrumentGroupCatalog catalog();

    // --- Effective-config resolver façade ---
    InstrumentEffectiveConfigResolver resolver();

    // --- Listener subscriptions ---
    void onGroupCreated(GroupCreatedListener listener);
    void onGroupUpdated(GroupUpdatedListener listener);
    void onGroupDeleted(GroupDeletedListener listener);
}
```

Async `CompletableFuture` returns mirror `MembershipService`'s contract: completes on durable broadcast in B/C JDBC source, on apply in A and B/C YAML source.

#### `InMemoryInstrumentGroupService`

```java
public class InMemoryInstrumentGroupService implements InstrumentGroupService {
    private final ConcurrentHashMap<String, InstrumentGroup> groups = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Integer>> instrumentsByGroup = new ConcurrentHashMap<>();
    private final List<GroupCreatedListener> created = new CopyOnWriteArrayList<>();
    private final List<GroupUpdatedListener> updated = new CopyOnWriteArrayList<>();
    private final List<GroupDeletedListener> deleted = new CopyOnWriteArrayList<>();
    private final InstrumentService instrumentService;
    private final SystemConfigService systemConfigService;
    private final MarketProperties properties;
    private final InstrumentEffectiveConfigResolver resolver;

    // ... constructors wire DEFAULT group materialization and instrument listener
    // that maintains instrumentsByGroup index.

    @Override
    public CompletableFuture<InstrumentGroup> createGroup(
            NewGroupRequest req, Principal who, String reason) {
        Throwable ingress = validateCreate(req, who, reason);
        if (ingress != null) return CompletableFuture.failedFuture(ingress);
        long ts = currentNanos();
        InstrumentGroup g = req.toGroup(ts);
        InstrumentGroup prior = groups.putIfAbsent(g.groupId(), g);
        if (prior != null) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("DUPLICATE_GROUP_ID: " + g.groupId()));
        }
        instrumentsByGroup.putIfAbsent(g.groupId(), ConcurrentHashMap.newKeySet());
        fireCreated(g, ChangeSource.REST);
        // No instruments yet assigned — resolver invalidation is unnecessary
        return CompletableFuture.completedFuture(g);
    }

    // updateGroup, deleteGroup follow the same shape with the appropriate
    // validators and listener fan-out. deleteGroup checks instrumentsByGroup
    // and rejects with GROUP_NOT_EMPTY.
}
```

The instrument listener wired in the constructor maintains the `instrumentsByGroup` index:

```java
instrumentService.onInstrumentUpdated((oldI, newI, source) -> {
    String oldGid = oldI != null ? oldI.groupId() : null;
    String newGid = newI.groupId();
    if (!Objects.equals(oldGid, newGid)) {
        if (oldGid != null) instrumentsByGroup.get(oldGid).remove(newI.id());
        instrumentsByGroup
            .computeIfAbsent(newGid, k -> ConcurrentHashMap.newKeySet())
            .add(newI.id());
        resolver.rebuildForInstrument(newI.id(), source);
    }
});
```

#### `InstrumentEffectiveConfigResolver`

The hot-path data structure:

```java
public final class InstrumentEffectiveConfigResolver {
    private final ConcurrentHashMap<Integer, InstrumentEffectiveConfig> cache =
            new ConcurrentHashMap<>();
    private final InstrumentService instrumentService;
    private final InstrumentGroupCatalog groupCatalog;
    private final SystemConfigService systemConfig;
    private final MarketProperties properties;
    private final List<EffectiveConfigChangeListener> listeners =
            new CopyOnWriteArrayList<>();

    /// Hot-path accessor — lock-free, allocation-free.
    public InstrumentEffectiveConfig effective(int instrumentId) {
        InstrumentEffectiveConfig ec = cache.get(instrumentId);
        if (ec == null) {
            // Cold-path miss — only on first access for a freshly-listed
            // instrument; rebuild on the calling thread.
            ec = rebuildSync(instrumentId);
        }
        return ec;
    }

    @SuppressWarnings("unchecked")
    public <T> T effectiveValue(int instrumentId, GroupableField<T> field) {
        return (T) effective(instrumentId).value(field);
    }

    /// Rebuild — runs on the command-drain thread (single-threaded per
    /// process). Atomically replaces the cache entry and fires listeners
    /// for fields whose resolved value changed.
    void rebuildForInstrument(int instrumentId, ChangeSource source) {
        InstrumentEffectiveConfig oldEc = cache.get(instrumentId);
        InstrumentEffectiveConfig newEc = resolve(instrumentId);
        cache.put(instrumentId, newEc);
        if (oldEc != null) {
            fireFieldDiffs(instrumentId, oldEc, newEc, source);
        }
    }

    /// Group-update fan-out — invalidate every instrument in the group.
    void rebuildForGroup(String groupId, ChangeSource source) {
        Set<Integer> ids = groupCatalog.instrumentsInGroup(groupId);
        for (int id : ids) {
            rebuildForInstrument(id, source);
        }
    }

    private InstrumentEffectiveConfig resolve(int instrumentId) {
        Instrument i = instrumentService.findInstrument(instrumentId).orElseThrow();
        InstrumentGroup g = groupCatalog.find(i.groupId()).orElseGet(this::defaultGroup);
        EnumMap<GroupableField<?>, ResolutionTier> tier = new EnumMap<>(GroupableField.class);
        // For each field: tier-1 (instrument override) → tier-2 (group) → tier-3 (venue).
        TradingScheduleConfig schedule = pick(
                i.tradingScheduleOverride(), g.tradingSchedule(),
                properties.tradingSchedule(), GroupableField.TRADING_SCHEDULE, tier);
        Duration rfqWindow = pick(
                i.rfqQuoteWindowOverride(), g.rfqQuoteWindow(),
                systemConfig.get(ConfigKeys.RFQ_QUOTE_WINDOW),
                GroupableField.RFQ_QUOTE_WINDOW, tier);
        // ... remaining fields
        return new InstrumentEffectiveConfig(
                instrumentId, i.groupId(),
                schedule, rfqWindow, dealers, priceBand, risk, eligibility, tier);
    }

    private <T> T pick(@Nullable T inst, @Nullable T grp, T venue,
                       GroupableField<T> field,
                       EnumMap<GroupableField<?>, ResolutionTier> tier) {
        if (inst != null) { tier.put(field, ResolutionTier.INSTRUMENT); return inst; }
        if (grp  != null) { tier.put(field, ResolutionTier.GROUP);      return grp;  }
        tier.put(field, ResolutionTier.VENUE);
        return venue;
    }
}
```

`rebuildForInstrument` is package-private and only callable from `InMemoryInstrumentGroupService` and the broadcast tailer (drain-thread callers). Hot-path readers call only `effective` / `effectiveValue`, which never trigger a rebuild on the consumer thread once the cache is warm.

**Cold-start contract.** At startup, `InstrumentGroupConfiguration` calls `resolver.warmCache()` which iterates `instrumentService.allInstruments()` and rebuilds entries. New instruments listed at runtime (`onInstrumentListed`) trigger a rebuild on the listener (drain) thread before any consumer can read.

### 3.2 `market-api` — `Instrument` modification

```java
public record Instrument(
        int id,
        String symbol,
        // ... existing fields,
        String groupId,           // NEW
        long createdAtNanos,
        long updatedAtNanos
) {
    public Instrument {
        // existing validations
        Objects.requireNonNull(groupId, "groupId");
        if (groupId.isBlank()) {
            throw new IllegalArgumentException("groupId must not be blank");
        }
    }

    public Instrument withGroupId(String newGroupId, long timestampNanos) {
        return new Instrument(/* all fields */ newGroupId, createdAtNanos, timestampNanos);
    }
}
```

Backward compatibility for stored data: existing `instruments` JDBC table rows without `group_id` get a Flyway migration that adds the column with default `'DEFAULT'`. Existing YAML without `group-id` per-instrument binds to `"DEFAULT"` via Spring's default-value mechanism (the binding-friendly DTO declares the field with `@DefaultValue("DEFAULT")`).

### 3.3 `market-api` — `AdminCommandType` extension

```java
// --- Feature 033 — InstrumentGroupService ---
//
// Wire contract for 66..68: each AdminBroadcastFrame record carries one
// ENTITY_JSON entry. keyName = groupId. valueBytes = Jackson-serialized
// post-state InstrumentGroup (CREATE / UPDATE) or empty (DELETE).
// Reassignment uses the existing UPDATE_INSTRUMENT(61) command — the
// post-state Instrument carries the new groupId.
CREATE_INSTRUMENT_GROUP(66, false, true, false),
UPDATE_INSTRUMENT_GROUP(67, false, true, false),
DELETE_INSTRUMENT_GROUP(68, false, true, false),
```

Same `(sequenced=false, stateMutating=true, killSwitch=false)` shape as Phase 5 instrument commands — they propagate through the admin broadcast channel, not the matching sequencer.

### 3.4 `market-admin` — REST controller and FIX handler

`AdminInstrumentGroupRestController` follows the `AdminMembershipRestController` shape exactly:

- 100 ms default `timeoutMs`; configurable via constructor.
- `resolvePrincipal(HttpServletRequest)` reads `AdminApiKeyFilter.REQUEST_ATTRIBUTE`.
- Per-mutation `await` helper handles `TimeoutException` → 504, `ExecutionException` cause-translation (`ConfigValidationException` → 403/422 by code, `IllegalArgumentException` → 400/404 by code prefix `UNKNOWN_GROUP_ID` vs `GROUP_NOT_EMPTY` → 409, else 400, `RuntimeException` → 500).

Endpoints:

```java
@RestController
@RequestMapping("/admin/instrument-groups")
public class AdminInstrumentGroupRestController {
    @GetMapping ResponseEntity<?> listGroups();
    @GetMapping("/{groupId}") ResponseEntity<?> getGroup(@PathVariable String groupId);
    @GetMapping("/{groupId}/instruments") ResponseEntity<?> listInstruments(@PathVariable String groupId);
    @PostMapping ResponseEntity<?> createGroup(@RequestBody NewGroupRequestBody body, HttpServletRequest req);
    @PutMapping("/{groupId}") ResponseEntity<?> updateGroup(@PathVariable String groupId, @RequestBody GroupUpdateBody body, HttpServletRequest req);
    @DeleteMapping("/{groupId}") ResponseEntity<?> deleteGroup(@PathVariable String groupId, @RequestBody ReasonBody body, HttpServletRequest req);
}
```

Request bodies are mutable POJOs (Jackson-friendly); the controller maps them to `NewGroupRequest` / `GroupUpdate` records before calling the service.

`AdminFIXHandler.handleInstrumentGroupCommand` (new, parallel to `handleConfigCommand`) decodes UserRequest 35=BE per the wire contract: tag 553 (Username) = groupId, tag 554 (Password) = JSON payload (entire `NewGroupRequest` or `GroupUpdate` body), tag 58 (Text) = reason. Routes to `InstrumentGroupService.{createGroup, updateGroup, deleteGroup}` based on `commandType`.

### 3.5 `market-app` — YAML binding and Spring wiring

```yaml
market:
  instrument-groups:
    default-group-id: DEFAULT
    propagation-timeout-ms: 5000
    groups:
      - group-id: US_LARGE_CAP
        name: "US Large Cap Equities"
        trading-schedule:
          opening-auction-collecting: "09:25"
          opening-auction-uncrossing: "09:30"
          closing-auction-collecting: "16:25"
          closing-auction-uncrossing: "16:30"
        rfq:
          quote-window: PT30S
          dealers: [CLIENT2, CLIENT3]
        price-band:
          mode: PERCENT
          width-bps: 500
        session-type-eligibility: [ORDER_ENTRY, RFQ]
  instruments:
    - id: 1
      symbol: AAPL
      group-id: US_LARGE_CAP
      tick-size: 100
      lot-size: 1
      trading-mode: BOTH
```

`MarketProperties` extension:

```java
public record InstrumentGroups(
        String defaultGroupId,
        long propagationTimeoutMs,
        List<InstrumentGroupYaml> groups
) {
    @ConstructorBinding
    public InstrumentGroups(
            @DefaultValue("DEFAULT") String defaultGroupId,
            @DefaultValue("5000") long propagationTimeoutMs,
            @DefaultValue List<InstrumentGroupYaml> groups) {
        this.defaultGroupId = defaultGroupId;
        this.propagationTimeoutMs = propagationTimeoutMs;
        this.groups = groups;
    }
}
```

> **NB — known fragile-binding pitfall.** Per the auto-memory `feedback_record_constructor_binding.md`, any record under `MarketProperties` with a convenience constructor must be annotated `@ConstructorBinding`. The nested `InstrumentGroupYaml` record (and any sub-records) must be explicit single-constructor records or use `@ConstructorBinding`, otherwise Spring will silently bind the field to null under mixed CLI+YAML sources. `InstrumentGroupConfiguration` should fall back to `@Value` lookups for ground-truth values that absolutely cannot be null, mirroring how `RfqConfiguration` recovered from the same issue.

`InstrumentGroupConfiguration`:

```java
@Configuration
public class InstrumentGroupConfiguration {

    @Bean
    @ConditionalOnProperty(name = "market.config.source", havingValue = "yaml", matchIfMissing = true)
    public InstrumentGroupCatalog yamlInstrumentGroupCatalog(MarketProperties props) {
        return new YamlInstrumentGroupCatalog(props.instrumentGroups());
    }

    @Bean
    @ConditionalOnProperty(name = "market.config.source", havingValue = "jdbc")
    public InstrumentGroupCatalog jdbcInstrumentGroupCatalog(JdbcTemplate jdbc) {
        return new JdbcInstrumentGroupCatalog(jdbc);
    }

    @Bean
    public InstrumentGroupService instrumentGroupService(
            InstrumentGroupCatalog catalog,
            InstrumentService instrumentService,
            SystemConfigService systemConfig,
            MarketProperties properties) {
        return new InMemoryInstrumentGroupService(
                catalog, instrumentService, systemConfig, properties);
    }

    @Bean
    public InstrumentEffectiveConfigResolver instrumentEffectiveConfigResolver(
            InstrumentGroupService groupService,
            InstrumentService instrumentService,
            SystemConfigService systemConfig,
            MarketProperties properties) {
        InstrumentEffectiveConfigResolver r = new InstrumentEffectiveConfigResolver(
                instrumentService, groupService.catalog(), systemConfig, properties);
        // Wire group → resolver invalidation
        groupService.onGroupUpdated((old, ng, src) -> r.rebuildForGroup(ng.groupId(), src));
        groupService.onGroupCreated((g, src) -> { /* no instruments yet */ });
        groupService.onGroupDeleted((g, src) -> { /* instrumentsInGroup empty by precondition */ });
        instrumentService.onInstrumentListed((i, src) -> r.rebuildForInstrument(i.id(), src));
        instrumentService.onInstrumentUpdated((oldI, newI, src) -> r.rebuildForInstrument(newI.id(), src));
        // Warm cache for all instruments known at startup
        r.warmCache();
        return r;
    }

    @Bean
    @ConditionalOnProperty(name = "market.topology", havingValue = "B")
    @ConditionalOnProperty(name = "market.topology", havingValue = "C")
    public InstrumentGroupBroadcastTailer instrumentGroupBroadcastTailer(
            AdminBroadcastChannel channel,
            InstrumentGroupService service,
            InstrumentEffectiveConfigResolver resolver) {
        return new InstrumentGroupBroadcastTailer(channel, service, resolver);
    }
}
```

`MarketConfigValidator` adds:

```java
private void validateInstrumentGroups(MarketProperties props, ValidationReport report) {
    InstrumentGroups ig = props.instrumentGroups();
    Set<String> seenIds = new HashSet<>();
    for (InstrumentGroupYaml g : ig.groups()) {
        if (!seenIds.add(g.groupId())) {
            report.fatal("DUPLICATE_GROUP_ID", g.groupId());
        }
        // type checks against the closed group-able set
        for (String fieldName : g.unknownFields()) {
            report.fatal("UNKNOWN_GROUP_FIELD", g.groupId() + "." + fieldName);
        }
    }
    Set<String> known = seenIds;
    if (!known.contains(ig.defaultGroupId())) {
        // OK — default group is auto-materialized; no fatal
    }
    for (InstrumentYaml inst : props.instruments()) {
        String gid = inst.groupId() == null ? ig.defaultGroupId() : inst.groupId();
        if (!gid.equals(ig.defaultGroupId()) && !known.contains(gid)) {
            report.fatal("UNKNOWN_GROUP_REFERENCE", inst.id() + "→" + gid);
        }
    }
    // DEFAULT group declared with values different from venue defaults → WARN
    InstrumentGroupYaml dg = ig.groups().stream()
            .filter(g -> g.groupId().equals(ig.defaultGroupId()))
            .findFirst().orElse(null);
    if (dg != null && !matchesVenueDefaults(dg, props)) {
        report.warn("DEFAULT_GROUP_DIFFERS_FROM_VENUE", dg.groupId());
    }
}
```

### 3.6 `market-rfq` consumer wiring

The RFQ engine currently reads per-instrument override fields directly from `Instrument`. After this feature, all group-able lookups go through the resolver:

```java
// OLD — RfqWindowStrategy
Duration window = instrument.rfqQuoteWindowOverride() != null
        ? instrument.rfqQuoteWindowOverride()
        : properties.rfq().quoteWindow();

// NEW
Duration window = resolver.effectiveValue(instrument.id(), GroupableField.RFQ_QUOTE_WINDOW);
```

The resolver's accessor returns the same value the old code computed, but now also picks up the group tier. RFQ engine constructor signature gains an `InstrumentEffectiveConfigResolver` parameter; Spring wiring updates accordingly.

In Topology C with multiple RFQ engines, each engine has its own `InstrumentEffectiveConfigResolver` instance backed by its own `InstrumentGroupService` overlay. Both resolvers consume the same broadcast channel and converge on the same effective config within the propagation budget.

### 3.7 Threading and allocation

- `InMemoryInstrumentGroupService` mutations run on the command-drain thread of the broadcast tailer (B/C) or the REST handler thread (A and B/C ingress). The service's own state is `ConcurrentHashMap`; listener fan-out is synchronous. All allocation happens on the mutation path — the hot path never allocates.
- `InstrumentEffectiveConfigResolver.effective` and `effectiveValue` are allocation-free: a single `ConcurrentHashMap.get` and a typed field read off the cached record. The cache record is immutable and reused across reads until the next rebuild.
- `rebuildForInstrument` allocates a new `InstrumentEffectiveConfig` and (in the listener fan-out) `EnumMap<GroupableField<?>, ResolutionTier>` for `sourceTier`. This runs on the drain thread and is amortized — no hot-path consumer pays this cost.
- The `EffectiveConfigChangeListener.onEffectiveConfigChanged` signature uses `Object` for old/new values to avoid per-field method explosion. Listeners that care about a specific field cast based on the `GroupableField` constant; the cast is verified by the resolver's typed accessor and is safe at runtime. This deliberately accepts a small autoboxing cost for primitive-typed fields on the listener path (rare event, off the hot path).

### 3.8 Wire encoding (admin broadcast)

Group commands reuse the existing `AdminBroadcastFrame.TypeTag.ENTITY_JSON` entry shape (see `market-transport/.../AdminBroadcastFrame.java`). Each frame carries:

| Field | Value |
|-------|-------|
| `commandType` | one of 66/67/68 |
| `entries[0].typeTag` | `ENTITY_JSON` (0x06) |
| `entries[0].keyName` | groupId (UTF-8) |
| `entries[0].valueBytes` | Jackson-serialized `InstrumentGroup` post-state (CREATE/UPDATE) or empty (DELETE) |
| `principal.id` | from `Principal` |
| `reason` | mandatory non-blank string |
| `wallClockNanos` | publisher's wall clock |

Identical shape to Phase 5 instrument commands, so no `AdminBroadcastFrame` changes are required and the existing replay-on-restart logic transparently handles group records.

---

## 4. Configuration

| Property | Type | Default | Module | Description |
|----------|------|---------|--------|-------------|
| `market.instrument-groups.default-group-id` | String | `"DEFAULT"` | `market-app` | Implicit group ID used when an instrument has no explicit assignment. |
| `market.instrument-groups.propagation-timeout-ms` | long | `5000` | `market-app` | Wait bound for create/update/delete `CompletableFuture`s. |
| `market.instrument-groups.groups[].group-id` | String | — | `market-app` | Unique group identifier; non-blank, alnum + `_` + `-`. |
| `market.instrument-groups.groups[].name` | String | — | `market-app` | Operator-readable group name. |
| `market.instrument-groups.groups[].trading-schedule` | nested | absent | `market-app` | Optional schedule override carried at the group tier. |
| `market.instrument-groups.groups[].rfq.quote-window` | Duration (ISO-8601) | absent | `market-app` | Optional RFQ quote-window override; `PT30S` style. |
| `market.instrument-groups.groups[].rfq.dealers` | List<String> | absent | `market-app` | Optional RFQ dealer allow-list. |
| `market.instrument-groups.groups[].price-band` | nested | absent | `market-app` | Optional price-band override. |
| `market.instrument-groups.groups[].risk-limits` | nested | absent | `market-app` | Optional risk-limit overrides; sub-schema owned by F-018. |
| `market.instrument-groups.groups[].session-type-eligibility` | Set<TradingMode> | absent | `market-app` | Optional eligibility filter for ORDER / RFQ / BOTH. |
| `market.instruments[].group-id` | String | absent (→ DEFAULT) | `market-app` | Per-instrument group assignment. |
| `market.config.source` | enum (`yaml`/`jdbc`) | `yaml` | `market-app` | Existing key — controls whether the JDBC-backed catalog and dual-writer beans are wired. |

Per-property type validation runs in `MarketConfigValidator` at startup; per-runtime mutation type validation runs in the `InstrumentGroupService.validateCreate` / `validateUpdate` ingress paths.

---

## 5. Migration / Rollout

The feature ships in five phases to keep risk small at each step.

1. **Phase A — `market-api` types only.** Add `InstrumentGroup`, `GroupableField`, `InstrumentEffectiveConfig`, `RiskLimitsConfig` placeholder, listener interfaces, `InstrumentGroupService` interface, `InMemoryInstrumentGroupService`, and `InstrumentEffectiveConfigResolver`. Add `groupId` field to `Instrument` (compact-constructor default `"DEFAULT"` for back-compat). Add wire values 66/67/68 to `AdminCommandType`. No Spring wiring yet, no consumer changes. Unit tests cover the resolver, the in-memory service, and `Instrument` serialization round-trip.
2. **Phase B — `market-app` Topology A wiring.** Add `MarketProperties.InstrumentGroups`, `InstrumentGroupConfiguration`, `MarketConfigValidator` extension, YAML schema. Wire the resolver for Topology A only. RFQ / matching consumers continue using direct `Instrument` overrides; the resolver runs in shadow mode (warmed but unread).
3. **Phase C — Consumer migration.** Switch `RfqWindowStrategy`, `RfqEngine` (dealers), `PriceBandValidator`, `LimitResolver`, and session accept-filter to use `InstrumentEffectiveConfigResolver` instead of direct `Instrument` lookup. Per-consumer integration test verifies the three-tier resolution.
4. **Phase D — Topology B/C broadcast.** Add `InstrumentGroupBroadcastTailer`; extend `AdminInstrumentGroupRestController` and `AdminFIXTranslator`; wire group commands through `AdminBroadcastChannel`. Run the new B/C integration test and the C distributed-RFQ system test.
5. **Phase E — JDBC source.** Add Flyway migration, `JdbcInstrumentGroupCatalog`, `InstrumentGroupJdbcDualWriter`. Enable when `market.config.source=jdbc`.

A `market.feature.instrument-groups.enabled` flag (default `true`) is **not** introduced. The DEFAULT group makes the feature transparent to deployments that don't define any groups: every instrument falls into DEFAULT and the resolver returns venue defaults. This simplifies rollout and matches the philosophy of how Phase 5 instrument-service rollout was handled (no flag).

Rollback strategy per phase:
- A: revert the commits — no production wiring, no risk.
- B: revert `InstrumentGroupConfiguration` bean definitions; consumers still bypass the resolver.
- C: per-consumer revert — each consumer is a small, isolated change.
- D: revert the broadcast tailer; mutations stop propagating cross-process but the in-memory state on each process remains consistent with its YAML startup snapshot.
- E: revert Flyway migration and JDBC beans; YAML source path is unaffected.

---

## 6. Dependencies on Other Features

| Feature | Dependency Type | Notes |
|---------|----------------|-------|
| [F-021 Operator Admin API](../../system-design/features/021-operator-admin-api/README.md) | Extends | New REST and FIX endpoints follow the established admin API shape; reuses `AdminApiKeyFilter`, `AdminFIXTranslator`, `AdminBroadcastChannel`. |
| [F-031 Admin Command Cross-Process Pipeline](../../system-design/features/031-…) (memory note: Phase 2) | Requires | Reuses `AdminBroadcastChannel` and `AdminBroadcastFrame.TypeTag.ENTITY_JSON` for cross-process propagation. |
| [F-011 RFQ Engine](../../system-design/features/011-rfq-engine/_index.md) | Extends | RFQ engine consumes group-tier overrides via the resolver; consumer wiring change in `RfqWindowStrategy` and `RfqEngine`. |
| [F-016 Market Phases & Auctions](../../system-design/features/016-market-phases-auctions/_index.md) | Extends | TradingScheduler consumes group-tier schedule via the resolver. |
| [F-018 Pre-Trade Risk Limits](../../system-design/features/018-pre-trade-risk-limits/README.md) | Co-evolves | F-018 owns the `RiskLimitsConfig` sub-schema; v1 ships with a placeholder. F-018 may extend without breaking the resolver contract. |
| [T-0012 RFQ per-instrument quote-window override](https://gitlab.com/soliscode/soliscode-market/-/issues/12) | Unblocks | T-0012 was blocked on this feature; once landed, T-0012's `RfqWindowStrategy` change becomes a one-line resolver call. |
| [ADR 015 Configuration Service](../../system-design/system/decisions/015-config-service.md) | Requires | Reuses the four established infrastructure primitives (ingress validation, sequencer/broadcast log propagation, overlay-on-baseline reads, listener dispatch on drain thread). |
| [ADR 016 Instrument Groups](../../system-design/system/decisions/016-instrument-groups.md) | Owns | Cross-cutting decisions: 1:1 cardinality, single-source assignment via `Instrument.groupId`, closed group-able field set, cached resolver, auto-materialized DEFAULT, topology coverage by reuse. |

---

## 7. Test Coverage Targets

JaCoCo thresholds for the new code (consistent with Wave-3/Wave-4 standards):

| Module | Threshold | Notes |
|--------|-----------|-------|
| `market-api` | maintained at 0.80 | New types and `InMemoryInstrumentGroupService` are pure, easily unit-tested. `InstrumentEffectiveConfigResolver` has full unit coverage including cold-path miss, group fan-out, listener diff. |
| `market-admin` | maintained at 0.80 | New REST controller follows existing controller-test pattern; FIX handler extension covered by the existing `AdminFIXHandlerTest` fixture. `AdminInstrumentGroupRestController` has its own mutation + error test class mirroring `AdminMembershipRestControllerMutationTest`. |
| `market-app` | maintained at 0.40 | New `@Configuration` class follows the existing exclusion list. `MarketConfigValidator` extension is unit-tested in isolation. Broadcast tailer + JDBC dual writer tested via `*B2ITest` integration tests. |

Critical non-coverage quality gates:

- **AC-15 (allocation-free hot path)** — JFR allocation profile under 1M consecutive `effectiveValue` calls; baseline established as one allocation per ~10⁶ calls (cold-path miss only). Run as part of the existing latency benchmark suite.
- **AC-9 (Topology C distributed propagation)** — `InstrumentGroupTopologyCSystemTest` brings up two RFQ engine processes on different simulated hosts, issues a group update against host 1's admin REST, and asserts both engines observe the new effective config within the 50ms p99 budget.

---

## 8. Open Questions for Tech-Design Review

1. **`RiskLimitsConfig` placeholder shape** — should v1 ship with the three-field placeholder above, or block the feature on F-018's stable schema? Recommendation: ship with the placeholder. F-018 is in flight and its schema is unlikely to land this quarter; blocking T-0006 would knock T-0012 further back.
2. **Audit table strategy** — extend the existing `config_audit` (with a `subject_kind` column) or create `instrument_group_audit`? Recommendation: extend `config_audit`. Operators audit "who changed what when"; the per-table split adds complexity without reducing query cost.
3. **`groupId` data type** — `String` (current proposal) or `int`? `String` matches operator/admin tooling and is more readable in audit logs; `int` is marginally faster on the hot path, but the resolver caches per-instrument so the comparison happens at most once per rebuild. Recommendation: `String`.
4. **Default-group serialization on the broadcast channel** — should DEFAULT-group reads be served from the in-memory materialized view only (current proposal) or also serialized when an operator explicitly calls `findGroup("DEFAULT")` with debug intent? Recommendation: in-memory only; debug introspection can be served by a `GET /admin/instrument-groups/DEFAULT` endpoint that materializes the view on-demand.
5. **Resolver listener API ergonomics** — `EffectiveConfigChangeListener` uses `Object` for old/new values to avoid per-field method explosion. Alternative is one listener interface per `GroupableField`. Recommendation: keep the single-interface design with `Object` payloads; the cast is verified by the typed `GroupableField<T>` constant and the call site is type-safe in practice. Consumers that care about exactly one field can subscribe via a small filter wrapper.

