# Feature Implementation Design: 038 — FIX Market Data Plugins

> Source: [docs/system-design/features/038-fix-market-data-plugins/](../../system-design/features/038-fix-market-data-plugins/)
> Status: Design complete — pre-implementation
> Related ADRs: [ADR 029](../../system-design/system/decisions/029-fix-md-plugin-translation-only-scope.md), [ADR 030](../../system-design/system/decisions/030-parallel-md-spis.md), [ADR 031](../../system-design/system/decisions/031-fix-md-strangler-fig.md)

---

## Summary

F-038 introduces a translation-only `ServiceLoader`-discovered SPI for FIX market-data wire formats, replacing F-026's direct `DeltaEncoder` / `SnapshotEncoder` calls with a `MdFixEventDispatcher` + `SafePluginProxy` indirection that targets the in-tree `fix.4.4.standard` reference plugin and any number of overlay or sibling dialect plugins (4.2, FIXT.1.1, per-counterparty overlays). The platform owns the QFJ acceptor, session machinery, shared `SubscriptionRegistry`, frame fan-out and entitlement model; plugins own only body encoding, per-session framing, dialect MDReqGrp extension parsing, and MDReqReject encoding. The dominant constraint is **byte-identity with F-026 wire output (MIG-2)** alongside an **allocation-free matching dispatch thread** — body encoding into one dispatcher-owned `byte[]` per plugin, hand-off via bounded SPSC frame queues to existing `IoThread` writers, and a hot-path `SafePluginProxy` whose sliding-window failure counter is a primitive ring with all admin-event emission shoved off-thread onto a dedicated writer.

## Decisions

| # | Title | Chosen option | Rationale |
|---|-------|---------------|-----------|
| 1 | SPI placement | All public SPI types in `market-api` (`com.soliscode.market.api.fixmd.spi`); plugin-internal infrastructure in `market-marketdata` | Third-party plugin jars compile against `market-api` only; preserves annotation-free, framework-free layer for the public contract; matches `BookDelta` / `BookChanged` placement precedent (F-026 §4.1). |
| 2 | Plugin manifest accessor | Single `manifest()` returning immutable `PluginManifest` record (`formatId`, `schemaVersion`, optional `extendsBase`, `beginString`, optional `applVerId`, optional `maxBodyBytes`) | One method instead of five separate accessors; record is naturally immutable; cached once at boot by the registry — eliminates the "what if `formatId()` returns a different value on the second call" trap. |
| 3 | Overlay base-encoder injection | Extend `start()` with `StartupContext` exposing `Optional<MdFixFormatPlugin> base()` | Standard pattern for dependency injection at lifecycle entry; standalone plugins observe `Optional.empty()` and ignore; overlay plugins call `ctx.base().orElseThrow()` once and capture into a final field — no per-event lookup, no nullability surprises. |
| 4 | Frame queue type | JCTools `SpscArrayQueue<FrameSlot>`, one per `IoThread`, bounded at `market.md-fix.frame-queue.capacity` (default 1024), drop-on-overflow with `md.fix.plugin.missed-frames.total` counter | Matches F-026's existing `IoThread` pool model; SPSC is the right shape (dispatcher is sole producer, writer is sole consumer); drop-on-overflow is the same back-pressure policy F-026's coalesce uses for slow subscribers — subscriber sees `RptSeq` gap and re-subscribes. |
| 5 | `SubscriptionRegistry` snapshot type | `Int2ObjectHashMap<SubscriberSnapshot[]>` (Agrona) under a single volatile reference | One Agrona `get` returns a packed array — a primitive index walk during fan-out, no `Iterator` allocation; whole-snapshot CoW swap on write keeps the read path lock-free per design §5.2.1. |
| 6 | `SafePluginProxy` implementation | Hand-rolled `final class` with one explicit wrapper method per SPI method; no JDK dynamic proxy, no Byte Buddy | Static dispatch keeps the JIT's options open; reflective proxies allocate per-call (`Object[]` args) and obscure stack traces; the hand-rolled wrapper is mechanical and trivially auditable for FMP-5 allocation discipline. |
| 7 | Registry / Spring wiring split | `MdFixPluginRegistry` is a plain Java class in `market-marketdata` taking a `List<MdFixFormatPlugin>` in its constructor; the `ServiceLoader.load(...)` call lives in a `@Bean` factory in `market-app` (`MdFixConfiguration`) | Keeps `market-marketdata` framework-free; tests inject mock plugin lists directly; production wiring resolves `ServiceLoader` once at the Spring layer where reflection / classpath scanning is already conventional. |
| 8 | QFJ effective-dictionary materialisation | `DictionaryMerger.merge` returns an internal `MergedDictionaryXml` record holding the merged `byte[]` of XML; the registry constructs `new quickfix.DataDictionary(ByteArrayInputStream)` once per plugin for QFJ session binding (`Session.setDataDictionary` at onLogon), and wraps the same XML bytes in `QfjMergedFixDictionary` (implements market-api's `MergedFixDictionary`) to hand back to plugins via `StartupContext.effectiveDictionary()`. Plugins receive a JDK-only `InputStream xmlBytes()` view; if a plugin wants a parsed `DataDictionary` it constructs one itself in `start()` (one-time boot cost). | `DataDictionary(InputStream)` is QFJ's only programmatic ingestion path; XML-as-bytes is the cleanest base-overlay merge surrogate; routing the QFJ type through an adapter keeps `market-api` JDK-only without forcing plugins to re-parse the XML if they want a parsed dictionary (they can opt in once at start). |
| 9 | Configuration binding | New `@ConfigurationProperties(prefix = "market.md-fix") @ConstructorBinding` record `MdFixProperties` with `@ConstructorBinding` sub-records for every nested level; cross-field validation via `@Validated` + `MdFixPropertiesValidator` | Per `feedback_record_constructor_binding.md` auto-memory, any nested record under a binder MUST carry `@ConstructorBinding` or it silently binds to null; separating `market.md-fix.*` from `MarketProperties` keeps the F-005 `market.sessions.*` namespace untouched per DIA-1. |
| 10 | Body-encode buffer type | `byte[]` with `(buf, offset, length)` slice on hand-off | Byte-identity with F-026's existing `DeltaEncoder.encodeBuffer` / `SnapshotEncoder.encodeBuffer` (both `byte[]`); writer thread copy is one `System.arraycopy`; plugins preferring Agrona can `UnsafeBuffer.wrap(buf, offset, length)` at zero allocation. |

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New classes | SPI interface `MdFixFormatPlugin`, `PluginManifest`, `StartupContext`, `MdRejectReason` enum, event-arg interfaces (`SnapshotEvent`, `IncrementalRefreshEvent`, `TradePrintEvent`, `SecurityStatusEvent`, `TradingSessionStatusEvent`, `InitialSnapshotRequest`, `HaltContext`), and the JDK-only adapter interfaces `MdRequestView` (typed read view over an inbound 35=V message) and `MergedFixDictionary` (read view over the post-merge FIX dictionary, exposes only `InputStream xmlBytes()`). All annotation-free; depend only on `java.*` — no Agrona, no QFJ, no Spring. Re-uses existing `Session` (`com.soliscode.market.api.Session`) and `BookChanged` types instead of introducing new session-handle or depth-snapshot types. |
| `market-marketdata` | New + modified | New: `MdFixPluginRegistry`, `SafePluginProxy`, `MdFixEventDispatcher`, `DictionaryMerger`, `MergedDictionaryXml` (internal record; was previously named `EffectiveDictionary`), `QfjMergedFixDictionary` (adapter exposing the merged XML to plugins via the `MergedFixDictionary` SPI interface), `SubscriberSnapshot`, `SessionState`, `FrameSlot`, `AdminEvent`, `AdminEventQueue`, `AdminEventWriterThread`, `MdRejectReasonValues`, `Fix44StandardPlugin` (the strangler-extracted reference plugin). Modified: `SubscriptionRegistry` (CoW + plugin-local slot + state field), `IoThread` / `IoDispatcher` (consume from frame queue, body→frame loop), `MarketDataAcceptor` (synthetic `InitialSnapshotRequest` enqueue + `quickfix.Session.setDataDictionary` at onLogon). F-026's `DeltaEncoder` / `SnapshotEncoder` retained under MIG-5 rollback preconditions. |
| `market-session` | New classes | `SessionDialectResolver` (DIA-1 mapping table); `QfjMdRequestView` (QFJ-backed adapter implementing `MdRequestView` over a `quickfix.Message` — used to translate inbound 35=V messages before passing to `parseDialectMdReqExtensions`); Logon-time validation hook that issues `Logout (35=5)` with the `INVALID_DIALECT_CONFIG` / `DIALECT_NOT_LOADED` / `BEGINSTRING_MISMATCH` / `APPLVERID_MISMATCH` `Text` token. |
| `market-app` | New + modified | New: `MdFixConfiguration` (`@Configuration` with `ServiceLoader`-driven `@Bean` factory for plugin registry, dispatcher, dictionary table, admin-event queue + writer thread, dialect resolver), `MdFixProperties` + nested sub-records, `MdFixPropertiesValidator`, `MdFixPluginsInfoContributor`, `MdSessionsInfoContributor`, `MdFixMetrics` (Micrometer counter + gauge holder). Modified: `MarketProperties` unchanged (F-038 lives in its own properties tree per Decision 9). |
| `market-marketdata-tests` | New tests | Plugin discovery / identity / overlay merge / safe-proxy unit tests; wire-diff parity ITs versus pre-strangler F-026; subscribe-mid-stream PENDING_SNAPSHOT ordering IT; back-pressure parity IT (per §7.3). |
| `market-session-tests` | New tests | Logon-reject ITs for DIA-2 / DIA-3 / DIA-4 / DIA-5; `MdFixPropertiesValidator` unit tests for DIA-7 / EXT-2. |

The module dependency graph stays a DAG: `market-marketdata` depends on `market-api` (new SPI types) but not on `market-session`; `market-session` depends on `market-api` (new SPI types only — never on plugin infrastructure); `market-app` depends on everything and is the sole site of `@Bean` / `@ConfigurationProperties` wiring.

## SBE Wire Format Changes

**None.** F-038 is FIX-MD only. No `MatchingCommand` / `MatchingEvent` SBE fields are added or modified. The matching layer continues to emit `BookChanged`, `BookDelta`, `Trade`, `SecurityStateEvent`, and `SystemEvent` via the existing per-instrument off-critical-path queue; F-038 reads them and translates to FIX, leaving the SBE wire format and the F-037 SBE feed untouched (per ADR 030).

## New Classes

### `MdFixFormatPlugin` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** The SPI contract every FIX MD plugin (in-tree or third-party) implements. Source of truth for what the platform invokes; pure interface, no default methods that allocate.
**Module:** `market-api`
**Thread safety:** Implementations MUST be safe under the threading contract documented per method (body-encode on matching dispatch thread; framing on writer thread; dialect hooks on session thread; lifecycle on startup thread).
**Dependencies:** None at the type level; implementations receive `StartupContext`, event-arg records, and `MdRejectReason` enum values at call time.

#### Key Methods

```java
public interface MdFixFormatPlugin {

    PluginManifest manifest();

    InputStream dictionarySource() throws IOException;

    void start(StartupContext ctx) throws Exception;
    void stop() throws Exception;

    // matching dispatch thread; allocation-free; returns -1 on overflow
    int encodeIncrementalRefreshBody(IncrementalRefreshEvent event, byte[] buf, int offset);
    int encodeSnapshotFullRefreshBody(SnapshotEvent event, byte[] buf, int offset);
    int encodeTradePrintBody(TradePrintEvent event, byte[] buf, int offset);
    int encodeSecurityStatusBody(SecurityStatusEvent event, byte[] buf, int offset);
    int encodeTradingSessionStatusBody(TradingSessionStatusEvent event, byte[] buf, int offset);

    // writer thread; may allocate
    int frameForSession(byte[] bodyBuf, int bodyOffset, int bodyLength,
                        Session session, byte[] outBuf, int outOffset);

    // session thread; may allocate; returns immutable opaque record or null
    Object parseDialectMdReqExtensions(Session session, MdRequestView request);

    // session thread; may allocate
    int encodeMdRequestReject(Session session, MdRejectReason reason,
                              CharSequence mdReqId, byte[] outBuf, int outOffset);
}
```

`Session` is the existing `com.soliscode.market.api.Session` record (`targetCompId`, `senderCompId`, `firmId`, `sessionType`, `allowedInstrumentIds`, etc.) — already present in `market-api` and JDK-only. `MdRequestView` is a new JDK-only adapter interface in `market-api` (defined below); the SPI does **not** expose `quickfix.Message` to plugins, allowing the entire SPI surface to compile against `market-api` alone. The platform constructs a `QfjMdRequestView` in `market-session` that wraps a parsed `quickfix.Message` and feeds it into `parseDialectMdReqExtensions`.

#### State
None at the interface level. Implementations hold encoder state (header encoders, group encoders) constructed at `start()` and reused per call per §4.4.1.

---

### `PluginManifest` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** Immutable identity + capability declaration accessed exactly once per plugin at boot.
**Module:** `market-api`
**Thread safety:** Immutable record — safely published.
**Dependencies:** None.

```java
public record PluginManifest(
    String formatId,
    int schemaVersion,
    String beginString,
    Optional<String> extendsBase,   // present iff overlay (EXT-1)
    Optional<String> applVerId,     // wire enum value (e.g. "9" for FIX 5.0 SP2); required when beginString=FIXT.1.1 (DIA-5)
    int maxBodyBytes                // ≤ 0 → use default 8 KB (§4.4.1 Sizing)
) { }
```

Validation (FMP-3 uniqueness, EXT-2 / EXT-5 / EXT-6 overlay constraints, DIA-5 ApplVerID-iff-FIXT.1.1) lives in `MdFixPluginRegistry`, not in the record constructor — the registry has the cross-plugin context needed to compute those checks.

---

### `StartupContext` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** Lifecycle dependency surface passed to `start()`; the only place a plugin can pick up the base-encoder reference (Decision 3).
**Module:** `market-api`
**Thread safety:** Used once on the startup thread; not held past `start()` return.

```java
public interface StartupContext {
    Optional<MdFixFormatPlugin> base();        // empty for standalone; present for overlay (EXT-3)
    Map<String, String> pluginConfig();     // market.md-fix.plugins.<formatId>.config.* (opaque)
    MergedFixDictionary effectiveDictionary();  // post-merge view; plugins may construct a DataDictionary from xmlBytes() once at start
}
```

`MergedFixDictionary` is the JDK-only SPI view defined below; it carries only the merged XML bytes (and a `formatId` accessor for diagnostics). A plugin that wants a parsed `quickfix.DataDictionary` constructs one in `start()` from `effectiveDictionary().xmlBytes()` — that re-parse is a one-time boot cost. The platform keeps its own pre-parsed `quickfix.DataDictionary` cached internally for QFJ session binding; it is **not** shared with plugins because doing so would force `market-api` to depend on QFJ.

---

### `MdRejectReason` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** Canonical platform-side rejection reason for `35=Y MarketDataRequestReject` (Rule SUB-8). Plugins translate to dialect wire codes.
**Module:** `market-api`

```java
public enum MdRejectReason {
    UNKNOWN_SYMBOL,
    UNAUTHORIZED,
    SUBSCRIPTION_LIMIT_EXCEEDED,
    DUPLICATE_MDREQID,
    FEATURE_NOT_ENABLED
}
```

---

### `MdRequestView` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** JDK-only typed read view over an inbound `35=V MarketDataRequest`, handed to `parseDialectMdReqExtensions`. Allows `market-api` to remain QFJ-free while letting plugins read both standard and dialect-extension tags. The platform-side adapter (`QfjMdRequestView` in `market-session`) wraps a parsed `quickfix.Message` and exposes the same surface.
**Module:** `market-api`
**Thread safety:** Single-reader on the QFJ session thread for the duration of the `parseDialectMdReqExtensions` call. Implementations may be flyweights — plugins MUST NOT retain a reference past the SPI call return.

```java
public interface MdRequestView {
    /** MDReqID — tag 262, ASCII. */
    CharSequence mdReqId();
    /** SubscriptionRequestType — tag 263 ('0'=Snapshot, '1'=Subscribe, '2'=Unsubscribe). */
    char subscriptionRequestType();
    /** MarketDepth — tag 264 (0 = full book). */
    int marketDepth();
    /** MDUpdateType — tag 265 ('0'=FullRefresh, '1'=IncrementalRefresh), or -1 if absent. */
    int mdUpdateType();

    /** True iff the FIX tag is present on this message. */
    boolean hasField(int tag);
    /** Tag value as string, or null if absent. Plugins may pass any tag number including dialect-extended tags. */
    CharSequence getString(int tag);
    /** Tag value as int, or `Integer.MIN_VALUE` if absent or unparseable. */
    int getInt(int tag);
    /** Tag value as single char, or `(char) 0` if absent. */
    char getChar(int tag);
}
```

Group-iteration helpers (e.g., walking `NoMDEntryTypes` (267) or `NoRelatedSym` (146) entries) are deferred to a future SPI bump (`schemaVersion = 2`). v1 dialects in flight do not require sub-group extensions; if a future plugin does, the SPI is versioned per FMP-3.

---

### `MergedFixDictionary` (`com.soliscode.market.api.fixmd.spi`)

**Purpose:** JDK-only view of the post-merge effective FIX dictionary handed to plugins via `StartupContext.effectiveDictionary()`. Exposes the merged XML bytes so plugins can construct a `quickfix.DataDictionary` (or any other engine-specific representation) once at `start()` without forcing `market-api` to depend on QFJ.
**Module:** `market-api`
**Thread safety:** Read on the startup thread by exactly one plugin's `start()` call. The underlying byte storage is immutable for the lifetime of the registry; `xmlBytes()` returns a fresh `InputStream` per call so callers may consume it independently.

```java
public interface MergedFixDictionary {
    /** The plugin's formatId — for diagnostics and log correlation. */
    String formatId();
    /** A fresh InputStream over the merged dictionary XML bytes. Each call returns a new stream. */
    InputStream xmlBytes();
    /** Diagnostic metadata: number of tags present after merge. */
    int tagCount();
    /** Diagnostic metadata: number of tags added by an overlay (0 for standalone dictionaries). */
    int overlayAddedTagCount();
}
```

The internal record holding the bytes (`MergedDictionaryXml` in `market-marketdata`, previously named `EffectiveDictionary`) is wrapped by `QfjMergedFixDictionary` to expose this interface to plugins.

---

### `MdRejectReasonValues` (`com.soliscode.market.marketdata.fixmd.reject`)

**Purpose:** Constants holding the FIX 4.4 `MDReqRejReason` (tag 281) values and the suggested `Text` tokens from Rule SUB-8's translation table, used by `Fix44StandardPlugin.encodeMdRequestReject` and by future in-tree plugin authors as a reference baseline.
**Module:** `market-marketdata`
**Thread safety:** Constants only.

```java
public final class MdRejectReasonValues {
    public static final char FIX44_UNKNOWN_SYMBOL = '0';
    public static final char FIX44_DUPLICATE_MDREQID = '2';
    public static final char FIX44_OTHER = '9' /* '99' rendered */ ;
    // suggested Text bytes per Rule SUB-8 (pre-encoded as ASCII byte arrays to avoid String allocation per call)
    public static final byte[] TEXT_UNKNOWN_INSTRUMENT;
    public static final byte[] TEXT_NOT_ENTITLED;
    public static final byte[] TEXT_SUBSCRIPTION_LIMIT_EXCEEDED;
    public static final byte[] TEXT_DUPLICATE_MDREQID;
    public static final byte[] TEXT_FEATURE_NOT_ENABLED;
}
```

The byte arrays are immutable (final references; the plugin writes them with `System.arraycopy` into the outbound reject buffer — never mutates).

---

### Event-arg interfaces (`com.soliscode.market.api.fixmd.spi.events`)

**Purpose:** Read-only views of matching-layer events the dispatcher hands to body encoders. All carry `instrumentId` and `rptSeq` (Rule SUB-6 via T2-6 — `RptSeq` is passed in, never side-channel-read by plugins).
**Module:** `market-api`
**Thread safety:** Single-reader on the matching dispatch thread per event; the underlying flyweight is recycled after the dispatch returns.

```java
public interface SnapshotEvent {
    int instrumentId();
    long rptSeq();
    BookChanged depth();                     // existing market-api flyweight; level-indexed read-only depth view
    long sendingTimeNanos();                 // event-emit time (not framing time)
    OptionalInt haltStatus();                // present iff dispatched as part of halt/EOD (FIX tag 326 value, packed as int)
    Object pluginLocalState();               // SubscriberSnapshot's plugin-local extension slot for the encoding session (§5.2.1)
}

public interface IncrementalRefreshEvent {
    int instrumentId();
    long rptSeq();
    BookDelta delta();
    long sendingTimeNanos();
    Object pluginLocalState();
}

public interface TradePrintEvent {
    int instrumentId();
    long rptSeq();
    com.soliscode.market.api.FillEvent fill();
    long sendingTimeNanos();
    Object pluginLocalState();
}

public interface SecurityStatusEvent {
    int instrumentId();
    long rptSeq();
    char tradingStatus();   // FIX SecurityTradingStatus tag 326 value
    HaltContext halt();     // non-null on halt/EOD per §4.4
    long sendingTimeNanos();
    Object pluginLocalState();
}

public interface TradingSessionStatusEvent {
    long sendingTimeNanos();
    char tradSesStatus();   // FIX tag 340 value
    long pluginLocalState();
}

public interface InitialSnapshotRequest {
    int instrumentId();
    Session session();      // existing com.soliscode.market.api.Session record (targetCompId + senderCompId + firmId + ...)
}

public interface HaltContext {
    char securityTradingStatus();
    int  haltReasonCode();
}
```

The depth view re-uses the existing `com.soliscode.market.api.BookChanged` interface — same shape as the `DepthCacheEntrySnapshot` flyweight in earlier drafts, but already in market-api and JDK-only. The dispatcher owns the single `DepthCacheSnapshotProvider` (T-0104 contract) and produces a `BookChanged` flyweight view per event for the matching dispatch thread; the view is recycled after the dispatch returns. `OptionalChar` (which would otherwise be needed for `haltStatus()`) is not part of the JDK; we use `OptionalInt` and pack the FIX char value as the integer code-point — the encoder casts back to `char` when emitting tag 326.

---

### `SafePluginProxy` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Hand-rolled isolation decorator implementing `MdFixFormatPlugin` (Decision 6). Wraps every SPI call in try/catch, maintains a sliding-window failure ring, emits `MD-PLUGIN-DEGRADED` via the off-thread admin-event pipeline (§5.1.1).
**Module:** `market-marketdata`
**Thread safety:** Single-writer-per-method-thread for the failure ring (ring writes only happen inside the catch on whichever thread the SPI call ran). The "suppress" flag and the ring head are written from multiple threads (matching dispatch + writer + session) but the OBS-2 contract only requires *eventual* threshold detection, not perfect synchronisation — these are volatile primitives, no CAS, no locks.

#### Constructor Dependencies

```java
public SafePluginProxy(
    MdFixFormatPlugin delegate,            // the user plugin
    PluginManifest manifest,
    int consecutiveFailures,            // market.md-fix.plugin-degraded.consecutive-failures
    long windowNanos,                   // market.md-fix.plugin-degraded.window-seconds * 1e9
    MdFixMetrics metrics,               // Micrometer counters
    AdminEventQueue adminQueue,         // SPMC sink for MD-PLUGIN-DEGRADED
    AdminEventPool pool                 // per-proxy pool of pre-allocated AdminEvent records
)
```

#### Key Methods

One wrapper per SPI method (8 hot-path methods + lifecycle 2):

```java
public int encodeIncrementalRefreshBody(IncrementalRefreshEvent ev, byte[] buf, int off) {
    try {
        int n = delegate.encodeIncrementalRefreshBody(ev, buf, off);
        onSuccess();
        return n;
    } catch (Throwable t) {
        onFailure(t, "encodeIncrementalRefreshBody", ev.instrumentId());
        return 0;   // §4.5 zero-length sentinel
    }
}
```

The remaining body-encode wrappers follow the identical shape (different `eventType` string constant; `instrumentId` extracted from the appropriate event accessor).

`frameForSession` wraps the same way but with `sessionId = session.senderCompId()` captured for the error log (per §9 — writer-thread errors log `sessionId`, not `instrumentId`).

`parseDialectMdReqExtensions` wraps and returns `null` (sentinel for "no dialect state") on exception per §4.6 failure-mode.

`start(StartupContext)` and `stop()` wrappers re-throw at boot (per §9: `start()` exception fails boot; admin pipeline not yet running so no `MD-PLUGIN-DEGRADED`); `stop()` wrapper catches and logs ERROR but does not re-throw (best-effort shutdown).

#### State

```java
private final MdFixFormatPlugin delegate;
private final PluginManifest manifest;
private final long[] failureTimestamps;        // ring of size = consecutiveFailures
private int ringHead;                          // monotonic; modulo ring length on use
private volatile boolean suppressDegradedUntilSuccess;
private final long windowNanos;
private final Counter errorsCounter, degradedCounter;
private final AdminEventQueue adminQueue;
private final AdminEventPool pool;
// plus pre-allocated reusable scratch byte buffer for exception-message capture (avoids String allocation on hot path)
private final byte[] exceptionMessageScratch;
```

#### Allocation Guarantees

- **`onFailure(...)`**: writes one slot in `failureTimestamps` (primitive long write), increments `errorsCounter` (Micrometer `AtomicCounter`, allocation-free), conditionally polls one `AdminEvent` from `pool` (ref returned, no allocation), populates its fields (all primitive writes + one `byte[]` copy of the exception message into the record's pre-allocated `messageBytes` buffer, truncated at 512 bytes per OBS-2), and offers it to `adminQueue` (Agrona `OneToOneConcurrentArrayQueue.offer`, allocation-free on success). Worst-case allocation on the hot path is exactly zero. The `Throwable` itself was already allocated by the JVM at the throw site — the proxy does not add to it.
- **`onSuccess()`**: one volatile write to clear `suppressDegradedUntilSuccess`. No conditional branches that allocate.

---

### `MdFixPluginRegistry` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Owns the loaded-plugin catalogue. Performs boot-time identity validation (FMP-3), overlay resolution (EXT-2, EXT-5, EXT-6), dictionary merge (DIC-3 via `DictionaryMerger`), `SafePluginProxy` wrapping, lifecycle `start()`/`stop()` orchestration, and the OBS-3 / OBS-4 logging surface.
**Module:** `market-marketdata`
**Thread safety:** Single-threaded during boot (startup thread); read-only / immutable after boot, accessed by `MdFixEventDispatcher`, `MarketDataAcceptor`, and the info contributors.
**Dependencies:** Constructor-injected per Decision 7.

#### Constructor

```java
public MdFixPluginRegistry(
    List<MdFixFormatPlugin> plugins,           // typically from ServiceLoader, but tests inject mocks
    DictionaryMerger merger,
    MdFixMetrics metrics,
    AdminEventQueue adminQueue,
    AdminEventPool pool,
    MdFixProperties config,
    Clock clock
)
```

#### Key Methods

```java
void start();    // executes the §8.5 boot sequence; throws BootFailureException on any rule violation
void stop();     // sequential stop in (formatId, schemaVersion) order; logs but never re-throws (§9)

MdFixFormatPlugin pluginByFormatId(String formatId);      // returns SafePluginProxy
QfjMergedFixDictionary effectiveDictionary(String formatId);   // platform-internal; not exposed to plugins
quickfix.DataDictionary qfjDictionary(String formatId); // used by MarketDataAcceptor.onLogon for Session.setDataDictionary

Collection<PluginManifest> loadedManifests();          // for OBS-3 actuator
int pluginIndex(String formatId);                      // dense 0..N-1 index used by SubscriberSnapshot

// boot-time hooks for cross-validation
Set<String> knownFormatIds();                          // for MdFixPropertiesValidator (DIA-3 detection at boot)
```

#### State

```java
private final List<SafePluginProxy> proxies;                            // ordered by load
private final Map<String, SafePluginProxy> byFormatId;                  // O(1) lookup
private final Map<String, QfjMergedFixDictionary> dictByFormatId;
private final Object2IntHashMap<String> formatIdToIndex;                // Agrona; dense indices
private final long[] loadDurationsNanos;                                // per-plugin, indexed by pluginIndex
private final Logger log;
```

---

### `MdFixEventDispatcher` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Two-stage fan-out on the matching dispatch thread. (1) Body-encode once per plugin per event into the dispatcher-owned per-plugin buffer. (2) Iterate the `SubscriptionRegistry` snapshot for the event's instrument, schedule a `FrameSlot` onto each writer's SPSC queue per `(plugin, session)` pair.
**Module:** `market-marketdata`
**Thread safety:** Single-threaded — runs only on the matching dispatch thread. Holds no shared mutable state.
**Dependencies:**

```java
public MdFixEventDispatcher(
    MdFixPluginRegistry registry,
    SubscriptionRegistry subscriptions,
    DepthCacheSnapshotProvider provider,        // dispatcher-owned, single instance (§4.4.2 + T-0104)
    IoThread[] writers,                         // existing F-026 writer pool
    SpscArrayQueue<FrameSlot>[] frameQueues,    // one per writer
    Pool<FrameSlot> frameSlotPool,              // pre-allocated; same cardinality as queue capacity × writers
    MdFixMetrics metrics,
    MdFixProperties config
)
```

#### Key Methods

```java
void onBookChanged(int instrumentId, MutableBookChanged ev);
void onBookDelta(int instrumentId, MutableBookDelta ev);
void onTrade(int instrumentId, FillEvent ev);
void onSecurityStateEvent(int instrumentId, SecurityStateEvent ev);
void onSystemEvent(SystemEvent ev);                       // venue-wide; iterates all subscriptions
void onInitialSnapshotRequest(InitialSnapshotRequest req);  // §4.4.2 synthetic event

// halt/EOD: invoked as two SPI calls in one dispatch cycle (§4.4 halt paragraph)
void onHaltEvent(int instrumentId, SecurityStateEvent statusEv, MutableBookChanged frozenSnap);
```

Each method follows the same shape: stamp `rptSeq` from `DepthCacheEntry.lastSequenceNumber()` (BookChanged) or from the event itself (BookDelta), iterate the loaded-plugin list calling `proxy.encodeBody*`, examine the return length (0 → skip second stage for this plugin per §4.5 zero-length contract; -1 → treat as exception, increment missed-frames counter and skip), then iterate `SubscriberSnapshot[]` for `instrumentId`, for each subscriber whose `state` is `ACTIVE` (or whose state is `PENDING_SNAPSHOT` *and* this is the initial-snapshot path) push a `FrameSlot` to the writer's SPSC queue.

#### State

```java
private final byte[][] bodyBuffers;     // one per plugin index (§4.4.1 buffer-per-plugin)
private final DepthCacheSnapshotProvider provider;
private final SubscriptionRegistry subscriptions;
private final IoThread[] writers;
private final SpscArrayQueue<FrameSlot>[] frameQueues;
private final Pool<FrameSlot> frameSlotPool;
private final Counter missedFramesCounter;
```

#### Allocation Guarantees

Every per-event method runs on the matching dispatch thread, allocation-free: body buffers are reused (Decision 10, §4.4.1), `FrameSlot` is taken from a pre-allocated pool (returns to pool after writer drains), `SubscriberSnapshot[]` is iterated by primitive index, no `Iterator`, no boxing, no string formatting.

---

### `DictionaryMerger` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Implements the §6.2 merge algorithm — boot-time only, executed once per overlay. Produces a `MergedDictionaryXml` record (XML `byte[]` plus diagnostic provenance); the registry feeds the bytes into `new quickfix.DataDictionary(InputStream)` (Decision 8) and wraps both in a `QfjMergedFixDictionary` adapter.
**Module:** `market-marketdata`
**Thread safety:** Used only by the registry on the startup thread.

#### Key Methods

```java
MergedDictionaryXml merge(InputStream base, InputStream overlay, String overlayFormatId, String baseFormatId);
MergedDictionaryXml identity(InputStream base);    // for standalone plugins
```

The merge:
1. Parses both XML inputs into in-memory DOM trees (`javax.xml.parsers.DocumentBuilder`). Boot path; allocation is fine.
2. Walks the overlay's `<fields>`; for each declared tag number, checks against the base DOM. If the tag is present, throws `TagConflictException` naming the overlay, the base, and the conflicting tag number (EXT-4).
3. Walks the overlay's `<messages>`; for each message extension, validates the host message exists in the base and that the appended field does not already appear in the message body.
4. Emits the merged DOM as a `byte[]` (UTF-8) for QFJ ingestion.

Timeout enforcement: the registry wraps each merge call in a `Future` and `get(timeout, SECONDS)` per `market.md-fix.dictionary.load-timeout-seconds` (DIC-6); timeout → boot fails naming the plugin.

---

### `MergedDictionaryXml` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Record-value of `DictionaryMerger.merge` carrying the merged XML bytes plus diagnostic provenance (which tags came from base, which from overlay) for debug logging at boot. Renamed from `EffectiveDictionary` so the SPI-facing adapter (`MergedFixDictionary` in `market-api`) and the internal record do not share a name.
**Module:** `market-marketdata`

```java
public record MergedDictionaryXml(
    String formatId,
    byte[] mergedXml,
    int baseTagCount,
    int overlayAddedTagCount,
    List<String> appliedMessageExtensions
) { }
```

---

### `QfjMergedFixDictionary` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Adapter that wraps a `MergedDictionaryXml` and implements the `MergedFixDictionary` SPI interface so the registry can pass a JDK-only view to `StartupContext.effectiveDictionary()`. Also holds a reference to the pre-parsed `quickfix.DataDictionary` the platform uses for QFJ session binding (kept here so the registry has a single artifact per format).
**Module:** `market-marketdata`
**Thread safety:** Immutable post-boot; safely published through `StartupContext`.

```java
public final class QfjMergedFixDictionary implements MergedFixDictionary {
    private final MergedDictionaryXml merged;
    private final quickfix.DataDictionary qfjDict;   // for platform-internal QFJ session binding only

    public QfjMergedFixDictionary(final MergedDictionaryXml merged, final quickfix.DataDictionary qfjDict) {
        this.merged = merged;
        this.qfjDict = qfjDict;
    }

    @Override public String formatId() { return merged.formatId(); }
    @Override public InputStream xmlBytes() { return new ByteArrayInputStream(merged.mergedXml()); }
    @Override public int tagCount() { return merged.baseTagCount() + merged.overlayAddedTagCount(); }
    @Override public int overlayAddedTagCount() { return merged.overlayAddedTagCount(); }

    /** Package-private accessor for MarketDataAcceptor.onLogon(Session.setDataDictionary). Not exposed to plugins. */
    quickfix.DataDictionary qfjDictionary() { return qfjDict; }
}
```

---

### `SubscriberSnapshot` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Immutable record stored in the registry's per-instrument array (Decision 5). Carries the data the dispatcher needs without any further deref.
**Module:** `market-marketdata`
**Thread safety:** Immutable references; `state` is a `volatile` field on a small mutable holder reachable from the record (per design §5.2.1: state is a single-volatile-word transition, not a CoW rebuild).

```java
public record SubscriberSnapshot(
    Session session,                    // existing market-api Session record
    int pluginIndex,                    // dense index into MdFixPluginRegistry
    SessionStateHolder stateHolder,     // volatile state field (PENDING_SNAPSHOT → ACTIVE)
    Object pluginLocalState,            // opaque; from MdFixFormatPlugin.parseDialectMdReqExtensions
    byte[] mdReqId,                     // pre-encoded ASCII bytes for framer substitution
    long subscriptionEpoch              // for debug / OBS-7 actuator
) { }
```

`SessionStateHolder` is a tiny mutable class holding `volatile SessionState state` so that the transition `PENDING_SNAPSHOT → ACTIVE` is a single volatile write without rebuilding the CoW snapshot.

---

### `SessionState` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Per-subscription state machine values from design §5.2.1.
**Module:** `market-marketdata`

```java
public enum SessionState {
    PENDING_SNAPSHOT,    // subscribed, initial 35=W not yet on the wire — dispatcher skips incremental fan-out
    ACTIVE               // initial 35=W flushed by writer; incremental fan-out included
}
```

---

### `FrameSlot` (`com.soliscode.market.marketdata.fixmd`)

**Purpose:** Pre-allocated descriptor pushed onto the per-writer SPSC frame queue (Decision 4). Carries enough information for the writer to call `frameForSession` and then transition `PENDING_SNAPSHOT → ACTIVE` if this is the initial-snapshot frame.
**Module:** `market-marketdata`
**Thread safety:** Owned by one party at a time — dispatcher writes fields, offers to queue, writer reads fields and returns the slot to the pool.

```java
public final class FrameSlot {
    byte[] bodyBuf;          // reference into the dispatcher's per-plugin body buffer
    int    bodyOffset;
    int    bodyLength;
    SubscriberSnapshot subscriber;
    int    pluginIndex;
    boolean initialSnapshot;  // true → writer must transition state to ACTIVE after framing
    long   rptSeq;            // for debug + RptSeq-gap detection counters
    long   sendingTimeNanos;
}
```

**Hand-off ordering**: the dispatcher must ensure the body bytes are written before the slot is offered. The queue's offer provides happens-before for the writer's poll, so a single body fill + `frameQueue.offer(slot)` is sufficient — no additional fences needed because the matching dispatch thread is the sole writer of the body buffer and the dispatcher does not overwrite the buffer until all slots referencing the previous event have been drained. (For overlapping events on different plugins, each plugin has its own buffer per Decision 10 + §4.4.1.)

Buffer-reuse race avoidance: because **all sessions on plugin P consume the same body buffer reference**, and the dispatcher only overwrites that buffer on the *next* event for plugin P, the dispatcher must wait for the slowest writer to drain before reusing the buffer for the next event. In practice the SPSC queue's bounded capacity provides this back-pressure: if the queue is full, the dispatcher's `offer` fails, increments `missed-frames.total`, drops the frame for that session, and continues — the buffer is reusable on the next event because the queue capacity bounds in-flight slots referencing the buffer.

Wait — more precisely: the writer is the sole reader of `bodyBuf[bodyOffset..bodyOffset+bodyLength]` and **copies bytes out of `bodyBuf` into its own per-session framing buffer** (per design §4.4.1 hand-off paragraph) *before* signalling the slot is consumed. Because the writer's `IoThread` runs `frameForSession` and the consequent socket write atomically before returning the `FrameSlot` to the pool, the dispatcher must observe that all slots from the previous event have been returned to the pool before overwriting the body buffer. The pool itself is the synchronisation surface: `Pool.acquire()` blocks (or returns null and the dispatcher drops the frame, incrementing missed-frames) until prior slots are released. Implementation note: the pool's cardinality is `frame-queue.capacity × writers` so it cannot exhaust under nominal load.

---

### `AdminEvent` (`com.soliscode.market.marketdata.fixmd.admin`)

**Purpose:** Pool-allocated record carrying the OBS-2 `MD-PLUGIN-DEGRADED` payload from `SafePluginProxy` to the admin-event writer thread (§5.1.1).
**Module:** `market-marketdata`
**Thread safety:** Owned by one party at a time (proxy populates → queue → writer publishes → pool returns).

```java
public final class AdminEvent {
    String formatId;             // populated from proxy's manifest constant
    int    schemaVersion;
    long   errorCount;
    String lastExceptionType;
    final byte[] messageBytes;   // pre-allocated 512 bytes (OBS-2 truncation)
    int    messageLength;
    String lastEventType;        // SPI method name (constant String per call site)
    int    lastInstrumentId;     // -1 sentinel when not applicable
    long   timestampNanos;
}
```

Pool size 16 per proxy is comfortable (one burst-window's worth of degraded events before the writer thread drains).

---

### `AdminEventQueue` (`com.soliscode.market.marketdata.fixmd.admin`)

**Purpose:** Bounded SPMC queue receiving `AdminEvent` records from any `SafePluginProxy` and feeding the single `AdminEventWriterThread`. Implementation is Agrona's `OneToOneConcurrentArrayQueue` (despite the name) — there is exactly one consumer (the writer thread); the "SPMC" descriptor in design §5.1.1 reflects that multiple producers (proxies on different threads) push to it. Agrona's `ManyToOneConcurrentArrayQueue` is the correct primitive.
**Module:** `market-marketdata`

```java
public final class AdminEventQueue {
    private final ManyToOneConcurrentArrayQueue<AdminEvent> q;
    public boolean offer(AdminEvent ev);     // non-blocking; matching dispatch thread caller
    public AdminEvent poll();                 // writer thread caller
}
```

---

### `AdminEventWriterThread` (`com.soliscode.market.marketdata.fixmd.admin`)

**Purpose:** Single low-priority thread draining `AdminEventQueue` and calling `AdminBroadcastChannel.publish(adminEvent)` off the matching dispatch path (§5.1.1).
**Module:** `market-marketdata`
**Thread safety:** Owns the queue's consumer side; sole publisher to `AdminBroadcastChannel` for `MD-PLUGIN-DEGRADED` events.

```java
public final class AdminEventWriterThread implements Runnable {
    private final AdminEventQueue queue;
    private final AdminBroadcastChannel channel;
    private final AdminEventPool returnPool;
    private volatile boolean running = true;
    public void run() { /* poll → publish → return-to-pool loop with park on empty */ }
    public void shutdown();
}
```

---

### `SessionDialectResolver` (`com.soliscode.market.session.dialect`)

**Purpose:** F-005 extension that maps `SenderCompID → formatId` (DIA-1) and runs the Logon-time dialect checks (DIA-2 / DIA-3 / DIA-4 / DIA-5).
**Module:** `market-session`
**Thread safety:** Map is immutable after boot; reads happen on QFJ session threads.

#### Constructor

```java
public SessionDialectResolver(
    Map<String, String> senderToFormatId,                     // seeded from market.md-fix.dialects.*
    Function<String, Optional<PluginManifest>> manifestLookup,// injected from MdFixPluginRegistry
    @Nullable String defaultFormatId                          // seeded from market.md-fix.default-dialect
) { ... }
```

#### Key Methods

```java
ResolutionResult resolveAtLogon(String senderCompId, String beginString, String defaultApplVerId);
// ResolutionResult is a sealed-type: BoundTo(formatId, manifest) | RejectLogout(reasonToken)

@Nullable String addMapping(String senderCompId, String formatId);     // runtime mutation
@Nullable String updateMapping(String senderCompId, String formatId);
@Nullable String removeMapping(String senderCompId);
@Nullable String setDefaultDialect(@Nullable String formatId);
Optional<String> defaultDialect();
Map<String, String> mappingTable();                                    // unmodifiable live view
```

The method runs the DIA-* checks in order:
1. Look up `senderCompId` in `senderToFormatId`.
2. If absent: if `defaultFormatId != null` → bind to it (subsequent BeginString / ApplVerID validation still runs against the default plugin's manifest); else return `RejectLogout("INVALID_DIALECT_CONFIG: " + senderCompId)`.
3. Resolve the formatId via `manifestLookup`. If empty: `RejectLogout("DIALECT_NOT_LOADED: " + formatId)` (DIA-3 session-time fallback).
4. Compare manifest `beginString` to inbound `beginString`. Mismatch → `RejectLogout("BEGINSTRING_MISMATCH: expected=" + manifest.beginString() + " received=" + beginString)`.
5. If manifest `beginString.equals("FIXT.1.1")`: compare manifest `applVerId.get()` to inbound `defaultApplVerId`. Mismatch → `RejectLogout("APPLVERID_MISMATCH: expected=" + manifest.applVerId().get() + " received=" + defaultApplVerId)`.
6. Otherwise → `BoundTo(formatId, manifest)`.

**Runtime mutability.** Mapping mutations and `setDefaultDialect` take effect at the next Logon for the affected `SenderCompID`; existing logged-in sessions retain their original plugin binding until they log out and back in (matches `MembershipService`'s soft-delete semantics). Backing map is a `ConcurrentHashMap`; default formatId is `volatile`.

Boot-time validation (DIA-3 eager + DIA-7 duplicate + EXT-2 base-existence + default-dialect-loaded) lives in `MdFixPropertiesValidator` (below), not here, so that boot failures surface before `SessionDialectResolver` is even constructed.

---

### `QfjMdRequestView` (`com.soliscode.market.session.dialect`)

**Purpose:** QFJ-backed adapter that implements the market-api `MdRequestView` interface over a parsed `quickfix.Message`. Allows `MarketDataAcceptor.fromApp` to hand a JDK-only view of an inbound `35=V` to `MdFixFormatPlugin.parseDialectMdReqExtensions`, keeping `market-api` free of QFJ types.
**Module:** `market-session`
**Thread safety:** Single-reader on the QFJ session thread for the duration of the `parseDialectMdReqExtensions` call. The instance may be a per-thread reusable flyweight (one held in a `ThreadLocal` on the session thread) — plugins MUST NOT retain a reference past the SPI call return per the `MdRequestView` contract.

```java
public final class QfjMdRequestView implements MdRequestView {
    private quickfix.Message msg;   // bound per call via bind(); cleared in unbind()

    public void bind(final quickfix.Message message) { this.msg = message; }
    public void unbind() { this.msg = null; }

    @Override public CharSequence mdReqId()              { return msg.getString(262); }
    @Override public char subscriptionRequestType()      { return msg.getChar(263); }
    @Override public int marketDepth()                   { return msg.isSetField(264) ? msg.getInt(264) : 0; }
    @Override public int mdUpdateType()                  { return msg.isSetField(265) ? msg.getInt(265) : -1; }

    @Override public boolean hasField(final int tag)     { return msg.isSetField(tag); }
    @Override public CharSequence getString(final int tag) { return msg.isSetField(tag) ? msg.getString(tag) : null; }
    @Override public int getInt(final int tag)           { return msg.isSetField(tag) ? msg.getInt(tag) : Integer.MIN_VALUE; }
    @Override public char getChar(final int tag)         { return msg.isSetField(tag) ? msg.getChar(tag) : (char) 0; }
}
```

Per-thread reuse keeps the `MdRequestView` adapter allocation-free on the session thread. The view is read-only by contract — `bind()` / `unbind()` are package-private to `MarketDataAcceptor`.

---

### `MdFixProperties` (`com.soliscode.market.app.config.mdfix`)

**Purpose:** Spring-bound configuration record tree for `market.md-fix.*` (Decision 9). Separate top-level bean from `MarketProperties` per DIA-1 (parallel namespace, not nested).
**Module:** `market-app`
**Thread safety:** Immutable.

```java
@ConfigurationProperties(prefix = "market.md-fix")
public record MdFixProperties(
    boolean enabled,
    PluginDegraded pluginDegraded,
    FrameQueue frameQueue,
    AdminPipeline adminPipeline,
    Map<String, PluginEntry> plugins,         // keyed by formatId; `config` is the opaque plugin-specific map
    Map<String, String> dialects,             // senderCompId → formatId (DIA-1)
    String defaultDialect                     // empty string when no default is configured (DIA-1)
) {
    @ConstructorBinding public MdFixProperties { /* compact ctor; selected by Spring binder */ }
    public MdFixProperties() {                /* convenience: all-defaults disabled instance */
        this(false, PluginDegraded.defaults(), FrameQueue.defaults(), AdminPipeline.defaults(),
                Map.of(), Map.of(), "");
    }

    public record PluginEntry(Map<String, String> config) {
        @ConstructorBinding public PluginEntry { /* selected for nested-record binding */ }
        public PluginEntry() { this(Map.of()); }
    }
    public record PluginDegraded(int consecutiveFailures, int windowSeconds) {
        @ConstructorBinding public PluginDegraded { }
        public static PluginDegraded defaults() { return new PluginDegraded(3, 1); }
    }
    public record FrameQueue(int capacity) {
        @ConstructorBinding public FrameQueue { }
        public static FrameQueue defaults() { return new FrameQueue(1024); }
    }
    public record AdminPipeline(int queueCapacity, int perPluginPoolCapacity) {
        @ConstructorBinding public AdminPipeline { }
        public static AdminPipeline defaults() { return new AdminPipeline(256, 16); }
    }
}
```

Per the `feedback_record_constructor_binding.md` auto-memory: every compact constructor on a nested record that has a sibling convenience constructor carries `@ConstructorBinding`; otherwise Spring silently binds them to null under mixed CLI+YAML.

**Earlier draft cleanup.** Phase 1 dropped several records that the draft listed but the implementation never required: `SessionEntry` (its senderCompId → formatId role is served directly by the flat `Map<String,String> dialects`), `Migration.f026CompatDefault` (replaced by the configurable top-level `defaultDialect` property — same fallback semantic but generalised to any plugin), and `Dictionary(validationStrictness, loadTimeoutSeconds)` (the validation-strictness knob and load-timeout were not needed once the registry's strict-by-default `DataDictionary` parse was in place).

---

### `MdFixPropertiesValidator` (`com.soliscode.market.app.config.mdfix`)

**Purpose:** Cross-field boot validation (DIA-3, DIA-7, MIG-4 BeginString scope, EXT-2 base-existence). Runs after `MdFixPluginRegistry` is fully populated so that the loaded-plugin catalogue is the authoritative reference (DIA-1 ordering).
**Module:** `market-app`

```java
public final class MdFixPropertiesValidator {
    public MdFixPropertiesValidator(MdFixProperties props, MdFixPluginRegistry registry);
    public void validate(); // collects every violation into one IllegalStateException
}
```

Rules enforced (all in one pass so an operator sees the full picture in a single boot attempt):

  - **DIA-3** — every `dialects.<senderCompId>` value MUST resolve to a `formatId` in `registry.knownFormatIds()`.
  - **DIA-7** — Spring's `Map` binder already dedupes keys; the validator confirms defensively.
  - **EXT-2** — every loaded overlay's `manifest().extendsBase()` MUST resolve to a loaded base; re-checked here so configuration errors surface with a consistent message even though the registry's own `start()` would also reject.
  - **default-dialect** — when `defaultDialect` is non-empty, the named plugin MUST be loaded. Without this check, an unmapped Logon would fail at runtime with `DIALECT_NOT_LOADED` instead of at boot.

---

### `MdFixPluginsInfoContributor` (`com.soliscode.market.app.info`)

**Purpose:** Spring `InfoContributor` publishing `md.fix.plugins` (OBS-3, OBS-4 — including `loadDurationMs`).
**Module:** `market-app`
**Thread safety:** Reads `MdFixPluginRegistry.loadedManifests()` which is immutable after boot.

```java
@Component
public final class MdFixPluginsInfoContributor implements InfoContributor {
    @Override public void contribute(Info.Builder builder) {
        builder.withDetail("md.fix.plugins", registry.loadedManifests().stream().map(m -> Map.of(
            "formatId", m.formatId(),
            "schemaVersion", m.schemaVersion(),
            "extendsBase", m.extendsBase().orElse(null),
            "beginString", m.beginString(),
            "loadDurationMs", registry.loadDurationMs(m.formatId())
        )).toList());
    }
}
```

---

### `MdSessionsInfoContributor` (`com.soliscode.market.app.info`)

**Purpose:** Spring `InfoContributor` publishing `md.fix.sessions` (OBS-7). Lists every active FIX MD session with `(sessionId, formatId, schemaVersion, activeSubscriptions)`.
**Module:** `market-app`
**Thread safety:** Reads the live `SubscriptionRegistry` snapshot; iteration is over the immutable CoW array per §5.2.1.

---

### `MdFixMetrics` (`com.soliscode.market.marketdata.fixmd.metrics`)

**Purpose:** Holder for the OBS-1 / OBS-6 Micrometer instruments, registered once at boot with the venue's `MeterRegistry`.
**Module:** `market-marketdata`

```java
public final class MdFixMetrics {
    private final Counter.Builder errorsBuilder;            // md.fix.plugin.errors.total
    private final Counter.Builder degradedBuilder;          // md.fix.plugin.degraded.total
    private final Counter.Builder missedFramesBuilder;      // md.fix.plugin.missed-frames.total
    private final Gauge.Builder<?> subscriptionsActiveBuilder;  // md.fix.subscriptions.active (per-formatId gauge)
    public Counter errorsCounter(String formatId, int schemaVersion);
    public Counter degradedCounter(String formatId, int schemaVersion);
    public Counter missedFramesCounter(String formatId);
    // gauges register a ToDoubleFunction over SubscriptionRegistry.activeSubscriberCountByPlugin(pluginIndex)
}
```

Counters are cached per `(formatId, schemaVersion)` to avoid per-call `MeterRegistry.find(...)` overhead on the hot path.

---

### `Fix44StandardPlugin` (`com.soliscode.market.marketdata.fixmd.plugins.fix44standard`)

**Purpose:** Reference in-tree plugin (FMP-7) implementing `MdFixFormatPlugin`. Strangler-extract of F-026's `DeltaEncoder.encode` and `SnapshotEncoder.encode`. Wire output is byte-identical to F-026 modulo MIG-2 non-deterministic fields.
**Module:** `market-marketdata`
**Thread safety:** Stateless across calls except for the encoder state held in pre-allocated fields constructed at `start()`. `encodeBody*` is invoked on the matching dispatch thread and is allocation-free; `frameForSession` is invoked on the writer thread; both share the same plugin instance but different thread contexts hold different encoder state references (per-thread `ThreadLocal`-free design — each thread allocates its scratch via `start()` registration through `StartupContext`).

Wait — this needs to be more precise. F-038's plugin is invoked on multiple threads (matching dispatch, writers, session). The hand-rolled F-026 encoders today are single-threaded; the strangler must preserve that. The dispatcher's per-plugin body buffer (Decision 10) is single-threaded by construction (only the matching dispatch thread calls `encodeBody*`), so the body encoder state can be a single non-thread-local field. The framing path runs on a writer thread, and each writer holds its own pre-allocated framing scratch buffer (already F-026's pattern via `IoThread`). The session-thread hooks (`parseDialectMdReqExtensions`, `encodeMdRequestReject`) are not on the hot path and may allocate.

#### Key Methods

Delegates F-026's `DeltaEncoder.encodeBuffer(...)` and `SnapshotEncoder.encodeBuffer(...)` (now relocated *into* this plugin per §7) into:

```java
public int encodeIncrementalRefreshBody(IncrementalRefreshEvent ev, byte[] buf, int off) {
    return deltaEncoder.encode(ev.delta(), ev.rptSeq(), ev.sendingTimeNanos(), buf, off);
}
public int encodeSnapshotFullRefreshBody(SnapshotEvent ev, byte[] buf, int off) {
    return snapshotEncoder.encode(ev.depth(), ev.rptSeq(), ev.sendingTimeNanos(), buf, off);
}
// ... and the three remaining body encoders (trade/security-status/system-event)

public int frameForSession(byte[] bodyBuf, int bodyOff, int bodyLen,
                           Session session, byte[] outBuf, int outOff) {
    // FIX session header state (next MsgSeqNum, sender/target CompID byte caches) is held in
    // FixHeaderFramer per-writer state, keyed by Session.targetCompId(). The Session record
    // itself is value-typed (immutable identity); per-session mutable state lives in the framer.
    return fixHeaderFramer.frame(session, bodyBuf, bodyOff, bodyLen, outBuf, outOff);
}

public Object parseDialectMdReqExtensions(Session session, MdRequestView req) { return null; }   // no extensions

public int encodeMdRequestReject(Session session, MdRejectReason reason,
                                 CharSequence mdReqId, byte[] outBuf, int outOff) {
    return rejectEncoder.encode(MdRejectReasonTranslator.toFix44(reason), mdReqId, outBuf, outOff);
}
```

#### State

```java
private DeltaEncoder deltaEncoder;        // strangler-relocated from F-026
private SnapshotEncoder snapshotEncoder;  // strangler-relocated from F-026
private TradeEncoder tradeEncoder;
private SecurityStatusEncoder securityStatusEncoder;
private TradingSessionStatusEncoder tradingSessionStatusEncoder;
private FixHeaderFramer fixHeaderFramer;
private MdRequestRejectEncoder rejectEncoder;
```

All initialized in `start(StartupContext)`. Standalone — does not call `ctx.base()`.

---

## Modified Classes

### `DeltaEncoder` (`com.soliscode.market.marketdata`)

**Changes:**
- Moved from being directly invoked by `BookChangeConsumer` to being a private collaborator of `Fix44StandardPlugin`. Public API unchanged at the byte level; class signature widened to expose `encodeBuffer(BookDelta delta, long rptSeq, long sendingTimeNanos, byte[] buf, int offset)` so the plugin can call it with the dispatcher-supplied `(buf, offset)` instead of the previous internal buffer reference (the encoder still owns its own scratch buffer for the MDReqID two-segment trick, which is now invoked only at `frameForSession` time).
- Retained in the build until MIG-5 preconditions are met (rollback-viability per AC-28).

### `SnapshotEncoder` (`com.soliscode.market.marketdata`)

**Changes:**
- Same shape as `DeltaEncoder`: public API widened with a `(byte[] buf, int offset)` signature; old internal-buffer API marked `@Deprecated(forRemoval = true)` and retained until MIG-5 preconditions are met.

### `MarketDataAcceptor` (`com.soliscode.market.marketdata`)

**Changes:**
- At session establishment (QFJ `onLogon` hook): calls `SessionDialectResolver.resolveAtLogon(senderCompId, beginString, defaultApplVerId)`; if `RejectLogout`, sends `Logout (35=5)` with the reason token and disconnects. Otherwise calls `Session.setDataDictionary(registry.effectiveDictionary(formatId))` to bind the per-session dictionary (Decision 8).
- On inbound `35=V` after QFJ validation and entitlement check: invokes `proxy.parseDialectMdReqExtensions(session, message)` on the session thread (§4.6), atomically updates the `SubscriptionRegistry` snapshot with a new `SubscriberSnapshot` in `PENDING_SNAPSHOT`, then enqueues a synthetic `InitialSnapshotRequest(sessionId, instrumentId)` onto the per-instrument matching dispatch queue (§4.4.2). The acceptor does NOT call into the dispatcher directly.
- Unauthorized subscribe: invokes `proxy.encodeMdRequestReject(session, MdRejectReason.UNAUTHORIZED, mdReqId, outBuf, 0)` on the session thread and writes the framed reject directly to the session (no detour through the writer pool).
- F-026's existing inbound handling (snapshot vs. incremental request, MDReqID storage, entitlement check) is reused unchanged.

### `IoThread` / `IoDispatcher` (`com.soliscode.market.marketdata`)

**Changes:**
- Each `IoThread` gains a new SPSC `frameQueue: SpscArrayQueue<FrameSlot>` and a body→frame loop alongside its existing slot-coalesce machinery. The loop:
  1. Polls `frameQueue`; if non-null `slot`, calls `proxy.frameForSession(slot.bodyBuf, slot.bodyOffset, slot.bodyLength, slot.subscriber.session(), framingScratch, 0)`.
  2. Writes the framed bytes to the session socket.
  3. If `slot.initialSnapshot`, sets `slot.subscriber.stateHolder.state = ACTIVE` (single volatile write per §5.2.1).
  4. Returns the slot to the `FrameSlot` pool.
- The existing pending-slot coalesce machinery (F-026 IMD-08) is unchanged in structure but its `35=W` upgrade path now calls `proxy.encodeSnapshotFullRefreshBody` via `SafePluginProxy`, not `SnapshotEncoder.encode` directly (per §7.2 Tier 1 T1-7). The coalesce slot itself moves into the plugin-local extension state per §5.2.1, so overlay sessions carry overlay-augmented coalesced bytes (CR-2 fix).
- `IoDispatcher.dispatchDelta` / `dispatchSnapshot` are no longer called by `BookChangeConsumer` directly for FIX subscribers; that path is rewired through `MdFixEventDispatcher` (the SBE subscriber path through F-037 is unchanged).

### `SubscriptionRegistry` (`com.soliscode.market.marketdata`)

**Changes:**
- Reshaped from F-026's per-subscriber `SubscriberHandle` storage to the CoW snapshot model of §5.2.1: `volatile Int2ObjectHashMap<SubscriberSnapshot[]> snapshot`.
- Adds a `SessionStateHolder` per `SubscriberSnapshot` carrying the volatile `SessionState` field (PENDING_SNAPSHOT / ACTIVE).
- Adds a plugin-local extension slot on each `SubscriberSnapshot` (SUB-2).
- Adds `activeSubscriberCountByPlugin(int pluginIndex): int` for the OBS-6 gauge.
- Write path serialized by a single-writer guard (synchronized block on a sentinel) per §5.2.1; the registry's existing single-threaded F-026 subscribe model is generalized to support session threads as concurrent writers.
- Adds dialect-side hook to atomically replace the plugin-local extension on re-subscribe per §4.6.

### `BookChangeConsumer` (`com.soliscode.market.marketdata`)

**Changes:**
- The FIX dispatch path that previously called `IoDispatcher.dispatchDelta(...)` / `IoDispatcher.dispatchSnapshot(...)` now calls `MdFixEventDispatcher.onBookDelta(...)` / `.onBookChanged(...)`. The SBE path (if F-037 is wired in the same deployment) is unchanged.
- New: handles the synthetic `InitialSnapshotRequest` event in its dequeue loop by routing it to `MdFixEventDispatcher.onInitialSnapshotRequest(req)` instead of treating it as a `BookChanged` (§4.4.2).

## Data Flow

### 8.1 BookChanged → two sessions on different dialects

1. `InstrumentProcessor` (`market-matching`) emits a `MutableBookChanged` and enqueues onto the per-instrument off-critical-path queue.
2. `BookChangeConsumer` (matching dispatch thread `T6`) dequeues. Stamps `rptSeq = DepthCacheEntry.lastSequenceNumber()` post-apply.
3. Routes to `MdFixEventDispatcher.onBookChanged(instrumentId, ev)`.
4. Dispatcher iterates `MdFixPluginRegistry.proxies`:
   - `proxy44.encodeSnapshotFullRefreshBody(snapshotEvent, bodyBuf44, 0)` → returns N44.
   - `proxy42.encodeSnapshotFullRefreshBody(snapshotEvent, bodyBuf42, 0)` → returns N42.
5. Dispatcher reads `SubscriptionRegistry.snapshot.get(instrumentId)` → array `[subA(plugin44, ACTIVE), subB(plugin42, ACTIVE)]`.
6. For each subscriber whose `state == ACTIVE`: acquire a `FrameSlot` from pool, populate `(bodyBuf, bodyOffset, bodyLength, subscriber, pluginIndex, initialSnapshot=false, rptSeq)`, `frameQueues[writerIndex(subA)].offer(slot44)` and `frameQueues[writerIndex(subB)].offer(slot42)`.
7. Writer thread for subA polls `frameQueues[writerIndex(subA)]`, calls `proxy44.frameForSession(slot.bodyBuf, slot.bodyOffset, slot.bodyLength, subA.session(), framingScratch, 0)` → returns framed length M44. Writes framed bytes to subA's socket.
8. Writer for subB does the same with `proxy42`. Both sockets observe `RptSeq` from step 2 — same value, different wire encodings (AC-13, SUB-6).

### 8.2 Logon with no dialect mapping → INVALID_DIALECT_CONFIG Logout

1. QFJ acceptor receives `35=A Logon` with `SenderCompID=UNMAPPED` on a QFJ session thread.
2. `MarketDataAcceptor.onLogon(session, logonMsg)` invokes `SessionDialectResolver.resolveAtLogon("UNMAPPED", "FIX.4.4", null)`.
3. Resolver looks up "UNMAPPED" in `senderToFormatId` → absent. Checks `defaultFormatId`. If `null`: returns `RejectLogout("INVALID_DIALECT_CONFIG: UNMAPPED")`.
4. Acceptor logs WARN with `(senderCompId, INVALID_DIALECT_CONFIG)` (OBS-5).
5. Acceptor sends `Logout (35=5)` with `Text(58)="INVALID_DIALECT_CONFIG: UNMAPPED"` and disconnects. Session does not establish (AC-9).

### 8.3 35=V on overlay session with extended MDReqGrp tags

1. Client `C` bound to `fix.4.4.acme-2025` (established at logon, per-session dictionary already bound via `Session.setDataDictionary`) sends `35=V` with `NoMDEntries` repeating group plus user-defined tag `5002=G`.
2. QFJ on the session thread validates against the merged effective dictionary (tag 5002 is defined; AC-18 inverse path).
3. `MarketDataAcceptor.fromApp(...)` runs entitlement check (F-026 path; plugin-agnostic per SUB-5). Passes.
4. Acceptor calls `proxy.parseDialectMdReqExtensions(session, message)` → plugin returns `{acmeTier:'G'}` opaque record.
5. Acceptor obtains the writer lock, builds a new CoW snapshot of `SubscriptionRegistry`: adds `SubscriberSnapshot(session, pluginIndex=acmeIdx, stateHolder=new SessionStateHolder(PENDING_SNAPSHOT), pluginLocalState={acmeTier:'G'}, mdReqId=…)` to the array for the instrument; volatile-writes the new snapshot reference. Releases lock.
6. Acceptor enqueues `InitialSnapshotRequest(session, instrumentId)` onto the per-instrument matching dispatch queue. Returns from `fromApp` — session thread done.
7. Matching dispatch thread (`T6`) dequeues `InitialSnapshotRequest`, routes to `MdFixEventDispatcher.onInitialSnapshotRequest(req)`.
8. Dispatcher reads `DepthCacheEntry` for `instrumentId` via its own `DepthCacheSnapshotProvider`. Stamps `rptSeq`. Calls `proxyOverlay.encodeSnapshotFullRefreshBody(snapshotEvent, bodyBufOverlay, 0)`. The overlay plugin's encoder calls its captured `base.encodeSnapshotFullRefreshBody(snapshotEvent, buf, 0)` first (§6.5), then appends tags 5001/5002 from `snapshotEvent.pluginLocalState()`.
9. Dispatcher offers a `FrameSlot(..., initialSnapshot=true, ...)` onto the session's writer queue.
10. Writer thread polls, calls `proxyOverlay.frameForSession(...)`, writes framed `35=W` to socket, then `slot.subscriber.stateHolder.state = ACTIVE` (volatile write). Returns slot to pool.
11. Any `BookDelta` for this instrument that the dispatcher processed *during* the PENDING_SNAPSHOT window iterated the subscriber array and skipped this subscriber (state != ACTIVE), so no `35=X` reached the writer before the `35=W` (AC-26, Rule SUB-7).

### 8.4 Plugin throws during body encode

1. Matching dispatch thread `T6` invokes `proxy44Acme.encodeIncrementalRefreshBody(ev, bodyBufAcme, 0)`.
2. Inside the proxy's `try`: `delegate.encodeIncrementalRefreshBody(ev, ...)` throws `NullPointerException("npe in acme tag 5001 encode")`.
3. Catch block: `onFailure(t, "encodeIncrementalRefreshBody", ev.instrumentId())`:
   - `errorsCounter.increment()` (Micrometer `AtomicCounter`).
   - `failureTimestamps[ringHead++ % capacity] = System.nanoTime()`.
   - Inspect ring: oldest timestamp (`ringHead - capacity`) within `windowNanos` of newest → threshold breached.
   - `suppressDegradedUntilSuccess == false` → enter emission branch:
     - `degradedCounter.increment()`.
     - `AdminEvent ev = pool.acquire()` (non-blocking; falls through to drop if pool empty).
     - Populate `ev.{formatId, schemaVersion, errorCount, lastExceptionType="java.lang.NullPointerException", lastExceptionMessage (System.arraycopy from t.getMessage().getBytes(US_ASCII) into ev.messageBytes truncating at 512), lastEventType="encodeIncrementalRefreshBody", lastInstrumentId=ev.instrumentId(), timestampNanos=System.nanoTime()}`.
     - `adminQueue.offer(ev)` (Agrona `ManyToOneConcurrentArrayQueue.offer`).
     - `suppressDegradedUntilSuccess = true` (volatile write).
4. Proxy returns `0` (zero-length sentinel per §4.5).
5. Dispatcher observes `0` for this plugin → skips iterating subscribers for this plugin's slice. Other plugins (next iteration) proceed normally. Matching dispatch thread continues to the next event.
6. `AdminEventWriterThread` (separate low-priority thread) polls the queue, dequeues the populated `AdminEvent`, calls `AdminBroadcastChannel.publish(...)`, returns the record to the pool (AC-19, AC-20, AC-21).

### 8.5 Boot sequence

1. `MdFixConfiguration.mdFixPluginRegistry(...)` (a `@Bean` factory in `market-app`) runs `ServiceLoader.load(MdFixFormatPlugin.class)` and collects all impls into a `List<MdFixFormatPlugin>`.
2. Constructs `MdFixPluginRegistry(plugins, merger, metrics, adminQueue, pool, props, clock)`.
3. `registry.start()` executes:
   - For each plugin: `m = plugin.manifest()`. Validate `(formatId, schemaVersion)` uniqueness across the set (FMP-3 — boot fails naming both offending jars).
   - For each overlay (those with `m.extendsBase().isPresent()`): resolve base. Fail boot with `BootFailureException` naming overlay and missing base if not present (EXT-2). Fail boot if base is itself an overlay (EXT-5). Fail boot if a second overlay shares the same base (EXT-6).
   - For each plugin: call `plugin.dictionarySource()` (subject to `dictionary.load-timeout-seconds`). For standalones, wrap as `EffectiveDictionary` directly. For overlays, `DictionaryMerger.merge(baseDictBytes, overlayBytes, overlayFmtId, baseFmtId)` → boot fails on tag conflicts (EXT-4) or malformed XML (DIC-2).
   - For each plugin: construct `new quickfix.DataDictionary(new ByteArrayInputStream(effective.mergedXml))` (DIC-2 catches structural malformation here too). Cache by formatId.
   - For each plugin: wrap in `SafePluginProxy(plugin, manifest, …)`.
   - For each plugin in deterministic order (formatId lexicographic): `proxy.start(new StartupContextImpl(baseProxyIfOverlay, props.pluginConfig(fmtId), effectiveDict))`. Time-stamp the `start` return; record `loadDurationMs`.
   - Emit OBS-4 INFO log per plugin: `formatId`, `schemaVersion`, `extendsBase`, `loadDurationMs`.
4. `MdFixPropertiesValidator.validate(props, registry)` runs: eager DIA-3 check, EXT-2 reaffirmation (config-disabled-base case per the disabled-plugin edge case), DIA-7 duplicate-SenderCompID check (boot fails on any violation).
5. `SessionDialectResolver` constructed with `(dialects, registry::manifestByFormatId, props.hasDefaultDialect() ? props.defaultDialect() : null)`.
6. `MarketDataAcceptor` registered with QFJ; acceptor port binds; venue is ready (AC-1, AC-22).

If any of the above throws `BootFailureException`, the Spring context fails to start and the venue process exits non-zero (no half-loaded plugin set ever observes traffic).

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.md-fix.enabled` | boolean | `false` | Master switch for the FIX MD plugin subsystem. Default `false` keeps the subsystem dormant; deployments opt in by setting `true`. |
| `market.md-fix.plugins.<formatId>.config.*` | `Map<String, String>` | `{}` | Opaque plugin-private config passed to `StartupContext.pluginConfig()`. |
| `market.md-fix.dialects.<senderCompId>` | string | — | Per-session SenderCompID → formatId binding (DIA-1). Required for every FIX-MD-eligible SenderCompID unless `default-dialect` is set; absence → Logon reject `INVALID_DIALECT_CONFIG` (DIA-2). |
| `market.md-fix.default-dialect` | string | `""` | Fallback `formatId` for any SenderCompID that has no explicit `dialects.*` mapping. Empty string disables the fallback (strict mode). Subsequent `BeginString` / `ApplVerID` validation still runs against the default plugin's manifest, so misconfiguration still surfaces a clear reject. Runtime-mutable via `SessionDialectResolver.setDefaultDialect(...)`. |
| `market.md-fix.plugin-degraded.consecutive-failures` | int (≥1) | `3` | `SafePluginProxy` ring size; OBS-2 threshold. |
| `market.md-fix.plugin-degraded.window-seconds` | int (≥1) | `1` | Sliding-window width for OBS-2. |
| `market.md-fix.frame-queue.capacity` | int (≥1) | `1024` | Capacity of each writer's SPSC frame queue (§4.5.1, Decision 4). |
| `market.md-fix.admin-pipeline.queue-capacity` | int (≥1) | `256` | Capacity of the MPSC queue feeding the `AdminEventWriterThread`. |
| `market.md-fix.admin-pipeline.per-plugin-pool-capacity` | int (≥1) | `16` | Per-plugin `AdminEventPool` size. |

## Error Handling

| Error Condition | Handling | Response |
|----------------|----------|----------|
| Two plugins declare the same `(formatId, schemaVersion)` at boot | `MdFixPluginRegistry.start()` throws `BootFailureException` naming both jars; Spring context start fails; venue exits non-zero | AC-2; FMP-3 |
| Plugin `start(StartupContext)` throws | `SafePluginProxy.start` re-throws; registry catches, runs `stop()` on previously-started plugins in reverse order (best-effort), then re-throws `BootFailureException` naming the plugin and exception class/message | §9 start() row; §4.2 |
| Plugin `stop()` throws (graceful shutdown) | `SafePluginProxy.stop` catches and logs ERROR with `formatId`, `schemaVersion`, exception class, message; registry continues with remaining plugins in `(formatId, schemaVersion)` order; `MD-PLUGIN-DEGRADED` not emitted (admin pipeline tearing down) | §9 stop() row |
| Plugin throws during body encode | `SafePluginProxy.encodeBody*` catches; `errorsCounter.increment()`; ring-record; if threshold breached and `!suppressDegradedUntilSuccess`: `degradedCounter.increment()` + `adminQueue.offer(AdminEvent)`; returns 0; dispatcher skips frame stage for this plugin; ERROR log includes `formatId`, `schemaVersion`, `instrumentId`, `eventType`, exception class, message | AC-3, AC-19, AC-20, AC-21, FMP-6, OBS-1, OBS-2; design §8.4 |
| Plugin throws during `frameForSession` (writer thread) | `SafePluginProxy.frameForSession` catches on writer thread; same counter / ring / SPMC-offer path as body encode but ERROR log carries `sessionId` (= SenderCompID) instead of `instrumentId`; framing write skipped for this `(plugin, session)` pair; subscriber sees RptSeq gap, re-subscribes via F-026 protocol | AC-25, FMP-6, OBS-1, OBS-2 |
| Plugin throws during `parseDialectMdReqExtensions` (session thread) | `SafePluginProxy` catches; returns `null` to the acceptor; subscription is registered with empty `pluginLocalState`; counter increments; threshold-aware admin event | §4.6 failure mode, §9 |
| Body encode returns -1 (buffer overflow per §4.4.1) | Dispatcher treats identically to plugin exception: increments `errorsCounter` + ring-record; skips frame stage | §4.4.1 Overflow |
| Body encode returns 0 (zero-length, plugin threw or chose to skip) | Dispatcher MUST NOT call `frameForSession`; coalesce slot left in prior state; subscriber recovers via re-subscribe | §4.5 zero-length contract |
| `FrameSlot` pool exhausted (writer behind) | Dispatcher increments `missedFramesCounter`; drops the frame for the affected session; rate-limited WARN log; matching dispatch thread continues immediately | §4.5.1 overflow policy, design §10 |
| Overlay declares `extendsBase` for a plugin not loaded (or config-disabled) | `MdFixPluginRegistry.start()` throws `BootFailureException` naming overlay and missing base | AC-6, EXT-2 |
| Overlay dictionary defines a tag already in the base | `DictionaryMerger.merge` throws `TagConflictException`; registry re-throws as `BootFailureException` naming overlay, base, and conflicting tag number | AC-7, EXT-4, DIC-3 |
| Two overlays share the same `extendsBase` | `MdFixPluginRegistry.start()` throws `BootFailureException` naming both overlays and the base | AC-8, EXT-6 |
| Plugin dictionary XML malformed | `DictionaryMerger.identity` / `.merge` throws (`SAXParseException` wrapped); `BootFailureException` naming plugin | AC-17, DIC-2 |
| Plugin `dictionarySource()` exceeds load-timeout | `MdFixPluginRegistry.start()` cancels the `Future.get(timeout, SECONDS)`, throws `BootFailureException` naming plugin | DIC-6 |
| Per-session config maps a SenderCompID to an unknown formatId | Eager: `MdFixPropertiesValidator.validate` throws `BootFailureException` naming SenderCompID and unknown formatId. Late-bound: `SessionDialectResolver.resolveAtLogon` returns `RejectLogout("DIALECT_NOT_LOADED: " + formatId)`; acceptor sends `Logout (35=5)` and disconnects | AC-10, DIA-3 |
| Per-session config maps a SenderCompID to a formatId whose `beginString` mismatches Logon | `SessionDialectResolver.resolveAtLogon` returns `RejectLogout("BEGINSTRING_MISMATCH: …")` | DIA-4 |
| FIXT.1.1 `DefaultApplVerID` mismatch | `SessionDialectResolver.resolveAtLogon` returns `RejectLogout("APPLVERID_MISMATCH: …")` | AC-11, DIA-5 |
| Duplicate SenderCompID entries with different formatIds | `MdFixPropertiesValidator.validate` throws `BootFailureException` (detection lives at the property-source level via a custom `EnvironmentPostProcessor` because Spring's `Map` binder silently last-wins) | AC-12, DIA-7 |
| Inbound message fails effective-dictionary validation | QFJ emits `Reject (35=3)` natively with `SessionRejectReason` from the validation result. F-038 contributes nothing to the path; per-session dictionary was bound at logon time | AC-18, DIC-4 |
| Duplicate subscribe for existing `(session, instrumentId)` | Acceptor detects via CoW snapshot lookup; re-invokes `proxy.parseDialectMdReqExtensions(...)` and atomically replaces the plugin-local extension state; does NOT create a second `SubscriberSnapshot`; no error returned to client | AC-14, SUB-4 |
| Unauthorised subscribe | Acceptor calls `proxy.encodeMdRequestReject(session, MdRejectReason.UNAUTHORIZED, mdReqId, outBuf, 0)` and writes framed reject; no `SubscriberSnapshot` added | AC-15, AC-27, SUB-5, SUB-8 |
| Subscribe canonical rejection (each of 5 MdRejectReason values) | Acceptor invokes `proxy.encodeMdRequestReject` with the appropriate enum value; plugin translates via `MdRejectReasonValues` (or its own table); framed reject delivered to session | AC-27, SUB-8 |
| Venue restart | Subscriptions not persisted (SUB-3); plugin-local extension state lost; subscribers re-logon, re-issue `35=V`, plugin re-parses dialect extensions, fresh snapshot delivered via the §4.4.2 PENDING_SNAPSHOT path | AC-16, SUB-3 |
| Rollback-viability (clear `default-dialect` or revert to F-026 dispatch post-cutover) | `SessionDialectResolver` re-reads `default-dialect` at construction (Spring restart) or via runtime `setDefaultDialect(null)`; sessions previously routed via the default now reject `INVALID_DIALECT_CONFIG`; F-026 pre-strangler encoders remain in the build per MIG-5 until preconditions are met | AC-28, MIG-4, MIG-5 |

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|-----------------------|-----------|-------|
| AC-1 | `MdFixPluginRegistry`, `MdFixPluginsInfoContributor` | `start()`, `loadedManifests()`, `contribute(Info.Builder)` | ServiceLoader discovery + actuator info. |
| AC-2 | `MdFixPluginRegistry` | `start()` — identity uniqueness validation | Boot fails with both jars in message. |
| AC-3 | `SafePluginProxy`, `MdFixEventDispatcher` | `encodeBody*` catch + dispatcher's zero-length-skip | Other plugins / sessions unaffected. |
| AC-4 | `Fix44StandardPlugin` + delegated `DeltaEncoder` / `SnapshotEncoder` | `encodeIncrementalRefreshBody`, `encodeSnapshotFullRefreshBody`, `frameForSession` | Wire-diff IT against F-026 pre-strangler corpus. |
| AC-5 | Overlay plugin (Phase 3 in-tree reference) + `Fix44StandardPlugin` (delegated base) | overlay `encodeBody*` invokes captured `base.encodeBody*` first (§6.5) | Per-message wire-diff base-vs-overlay. |
| AC-6 | `MdFixPluginRegistry`, `DictionaryMerger` | `start()` — `extendsBase` resolution | EXT-2. |
| AC-7 | `DictionaryMerger` | `merge()` — tag-conflict scan | EXT-4 / DIC-3. |
| AC-8 | `MdFixPluginRegistry` | `start()` — overlay-base uniqueness check | EXT-6. |
| AC-9 | `SessionDialectResolver`, `MarketDataAcceptor` | `resolveAtLogon`, `onLogon` | `Logout (35=5)` with `Text=INVALID_DIALECT_CONFIG: <senderCompId>`. |
| AC-10 | `MdFixPropertiesValidator`, `SessionDialectResolver` | `validate`, `resolveAtLogon` | Eager at boot if all formatIds known; else session-time reject. |
| AC-11 | `SessionDialectResolver` | `resolveAtLogon` — DIA-5 ApplVerID byte-equal compare | `APPLVERID_MISMATCH`. |
| AC-12 | `MdFixPropertiesValidator` + custom `EnvironmentPostProcessor` | `validate` | DIA-7 — both formatIds named. |
| AC-13 | `MdFixEventDispatcher`, multi-plugin path | `onBookChanged` → per-plugin body encode + per-session frame | RptSeq sourced from `DepthCacheEntry.lastSequenceNumber()` once. |
| AC-14 | `MarketDataAcceptor`, `SubscriptionRegistry` | duplicate-subscribe path, atomic plugin-local replacement | No second `SubscriberSnapshot`; no error. |
| AC-15 | `MarketDataAcceptor`, `Fix44StandardPlugin.encodeMdRequestReject` | entitlement-check path | `35=Y` with F-026's reject reason. |
| AC-16 | `SubscriptionRegistry` (in-memory only) + session-level re-logon | — | SUB-3; venue restart drops state. |
| AC-17 | `DictionaryMerger`, `MdFixPluginRegistry` | XML parse on boot | Malformed XML names offending plugin. |
| AC-18 | QFJ + `MarketDataAcceptor` (binding effective dictionary at logon) | `Session.setDataDictionary(effectiveDict)` | QFJ emits `Reject (35=3)` natively. |
| AC-19 | `SafePluginProxy.onFailure`, `AdminEvent`, `AdminEventWriterThread`, `AdminBroadcastChannel` | threshold detection + payload populate + offer + publish | Full OBS-2 payload. |
| AC-20 | `MdFixMetrics`, `SafePluginProxy` | `errorsCounter.increment()`, `degradedCounter.increment()` | OBS-1 counters. |
| AC-21 | `SafePluginProxy` | `suppressDegradedUntilSuccess` flag + `onSuccess` clear | Re-fire policy. |
| AC-22 | `MdFixPluginsInfoContributor`, `MdSessionsInfoContributor`, `MdFixPluginRegistry.loadDurationMs` | actuator `md.fix.plugins` + `md.fix.sessions` | OBS-3 / OBS-4 / OBS-7. |
| AC-23 | `SubscriptionRegistry.activeSubscriberCountByPlugin`, `MdFixMetrics` gauge registration | Micrometer `Gauge.builder(...)` over `ToDoubleFunction` | OBS-6. |
| AC-24 | External: alert-rules catalogue in F-010 sourced from `md.fix.plugin.errors.total` rate | — | F-038 emits the metric; F-010 owns the alert. |
| AC-25 | `SafePluginProxy.frameForSession` catch path | ERROR log fields include `sessionId`; ring-record + admin event | Distinct from body-encode error context. |
| AC-26 | `MdFixEventDispatcher`, `IoThread` (state transition), `SubscriptionRegistry` (state field) | synthetic `InitialSnapshotRequest` enqueue + PENDING_SNAPSHOT skip + writer's volatile-write to ACTIVE | Rule SUB-7. |
| AC-27 | `Fix44StandardPlugin.encodeMdRequestReject`, `MdRejectReasonValues`, `MarketDataAcceptor` | reject path with each canonical enum value | SUB-8 translation table. |
| AC-28 | `SessionDialectResolver` (re-reads `default-dialect` on context restart; runtime `setDefaultDialect(null)`), retained `DeltaEncoder` / `SnapshotEncoder` (MIG-5 retention) | clear default → unmapped sessions → `INVALID_DIALECT_CONFIG`; F-026 path still in build | Rollback-viability. |

## Concurrency Notes

**Threads and ownership:**

- **Matching dispatch thread (`T6`, single)** — owned by `BookChangeConsumer`. Calls `MdFixEventDispatcher.onBookChanged / onBookDelta / onTrade / onSecurityStateEvent / onSystemEvent / onInitialSnapshotRequest / onHaltEvent`. Reads `SubscriptionRegistry.snapshot` (one volatile read per event; primitive index walk). Reads `DepthCacheStore` via the **dispatcher-owned** `DepthCacheSnapshotProvider` (single instance, never shared — per T-0104 flyweight contract). Writes one body buffer per plugin per event (Decision 10). Allocation-free per FMP-5 + §4.4.1 + §5.1.1 (SafePluginProxy ring + SPMC offer).
- **Writer threads (`IoThread` pool, F-026)** — each owns its own SPSC `frameQueue` and per-session framing scratch buffers. Polls queue → calls `proxy.frameForSession` → writes socket → returns slot to pool → if `initialSnapshot` then volatile-write the subscription's `state = ACTIVE`. May allocate (writer-thread allocation accepted per FMP-5).
- **QFJ session threads (one per inbound session)** — call `MarketDataAcceptor.fromApp` on inbound `35=V`. Run QFJ dictionary validation (per-session dictionary bound at onLogon). Run entitlement check. Call `proxy.parseDialectMdReqExtensions` (session-thread allocation OK). Acquire `SubscriptionRegistry` writer lock, build new CoW snapshot, volatile-write reference, release. Enqueue `InitialSnapshotRequest` onto the per-instrument matching dispatch queue. Return. Also handle `Logout (35=5)` reject path on dialect-config failures.
- **Admin-event writer thread (one)** — drains `AdminEventQueue`, calls `AdminBroadcastChannel.publish`, returns `AdminEvent` records to per-proxy pool. Park on empty. Off the matching dispatch hot path entirely.
- **Startup thread (one, boot only)** — runs `MdFixPluginRegistry.start()`, dictionary merge, `SafePluginProxy.start()` for each plugin. Allocation freely permitted.
- **Shutdown thread (one)** — runs `MdFixPluginRegistry.stop()` sequentially in `(formatId, schemaVersion)` order.

**Shared mutable state and access patterns:**

- **`SubscriptionRegistry.snapshot`** — volatile reference; CoW under a single-writer guard (session threads serialise on a sentinel). Matching dispatch thread reads the volatile once per event and treats the resulting `Int2ObjectHashMap<SubscriberSnapshot[]>` as immutable for the rest of the event handler. `SubscriberSnapshot.stateHolder.state` is a per-record volatile field with its own happens-before — the matching dispatch thread observes the writer's `state = ACTIVE` write the next time it reads it; intermediate stale reads simply mean the subscriber is skipped one extra time, which is correct (the snapshot is already framed and on the wire by the time `ACTIVE` is observable).
- **Body buffers (`bodyBuffers[pluginIndex]`)** — single-writer (matching dispatch thread), single-window of consistency per event. The dispatcher does not overwrite a buffer while slots referencing it are still in flight; the `FrameSlot` pool's cardinality (`frame-queue.capacity × writers`) plus the writer's copy-out-of-buffer-into-framing-scratch contract bound the window.
- **`SafePluginProxy.failureTimestamps`** — single-writer-per-call-thread for each ring slot; `ringHead` is volatile; not strictly synchronized across threads. OBS-2 contract requires only eventual threshold detection.
- **`AdminEventQueue` (Agrona `ManyToOneConcurrentArrayQueue`)** — many producers (every proxy on any thread), one consumer (the writer thread). Lock-free, allocation-free `offer` / `poll`.

**T-0104 `DepthCacheSnapshotProvider` contract:** F-038 holds exactly one provider instance, owned by `MdFixEventDispatcher`, used only on the matching dispatch thread. No session thread, no writer thread, no admin thread holds a provider — this is per the T-0104 contract that flyweight reuse is not thread-safe. The single-provider design is deliberately stricter than what T-0104 mandates (T-0104 allows one provider per thread); F-038 simply does not need providers on any other thread because snapshot encoding always runs on the dispatch thread (§4.4.2).

Cross-reference: the F-038 contributions to the concurrency map (the new SPSC frame queues, the CoW registry, the SafePluginProxy ring + SPMC admin queue) extend `docs/tech-design/concurrency.md` § (queue inventory) and § (thread inventory) — those sections need a follow-up update once F-038 lands.

## Market-Data Convergence (T-0140)

**Convergence invariant.** A FIX market-data subscriber's view *converges* to the committed order book: after the book quiesces, every subscriber holds a snapshot reflecting the current committed (non-torn, visible) state — a subscriber never *permanently* diverges. This is the property the subscribe↔delivery race violated (a subscriber stuck on a stale/empty snapshot forever).

**The race (two unordered channels).** A subscriber can be served by two snapshot channels on different threads with no happens-before between them: (1) the event-driven fan-out (`onBookChanged` → `dispatchSnapshotFullRefresh`), and (2) the subscribe-time initial-snapshot drain. Failure modes:
- **Race A** — a book change's fan-out fires before the subscription is visible in the CoW registry → `subscribersFor` is empty → the `35=W` is dropped, with no periodic re-snapshot to recover it.
- **Race B** — the initial snapshot and a fan-out arrive with no sequence arbitration, so a stale initial can supersede a fresher fan-out.

**Two mechanisms enforce convergence (both on the single MD dispatch thread):**

1. **Keep-highest-seq ordering guard.** Each `SubscriberSnapshot` tracks `lastSnapshotSeq` (the highest `35=W` `RptSeq` offered, advanced on a successful offer). `dispatchSnapshotFullRefresh` and `dispatchInitialSnapshotFor` skip any subscriber already at an equal-or-higher seq. A real book change advances the depth-cache sequence, so legitimate fan-outs always pass; this only drops a redundant/stale same-or-lower-seq snapshot (fixes Race B). When a fan-out supersedes a PENDING subscriber's initial it still flags `initialSnapshot` and transitions the subscriber to ACTIVE, so guarding out the later stale initial never strands it in PENDING.

2. **Convergence refresh** (`bridge.convergeSnapshots()` → `dispatcher.convergeStaleSnapshots(...)`), invoked from the MD driver's post-drain hook (the pump auxiliary on primaries, the `md-snapshot-delivery` loop on relays). Each pass re-emits a `35=W` to every **full-refresh** subscriber whose `lastSnapshotSeq` lags the current committed book sequence (read via the seq-lock-consistent provider), then advances `lastSnapshotSeq`. This self-heals a dropped fan-out (Race A) within one refresh cadence. **Incremental (`MDUpdateType=1`) subscribers and still-`PENDING_SNAPSHOT` subscribers are skipped**, so the sequence-exact `35=X` delta streams (and the `MarketDataIncrementalSystemTest` assertions) are never perturbed; the per-subscriber seq guard makes a converged subscriber a no-op (no double-send).

## Per-venue MarketDataProfile (T-0167)

`MarketDataProfile` (in `market-marketdata`) is the per-venue market-data behaviour profile, built once at wiring time from `market.market-data.profile.*` `@Value` scalars (assembled imperatively, sidestepping the nested-record binding fragility) and installed via `MdFixAcceptorBridge.configureProfile(...)`. Every knob's default reproduces pre-T-0167 behaviour, so an unconfigured venue is unchanged. Config keys / defaults:

| Key | Default | Effect |
|-----|---------|--------|
| `…profile.delivery-model` | `EVENTUALLY_CONSISTENT` | see below |
| `…profile.refresh-interval-millis` | `500` | periodic convergence / periodic-full / periodic-snapshot cadence |
| `…profile.conflation-interval-millis` | `0` (off) | coalescing window — when > 0, immediate fan-out is suppressed and a coalesced `35=W` is flushed at this cadence |
| `…profile.latency-millis` | `0` | artificial delivery latency — **knob present; behaviour deferred** (logs a warning if set; tracked in the latency follow-up) |
| `…profile.book-depth` | `0` (use `market.market-data.depth`) | per-profile snapshot depth |
| `…profile.subscribe-consistency` | `CONSISTENT_CAPTURE` | `CONSISTENT_CAPTURE` = seq-lock-consistent initial read; `BEST_EFFORT_CONVERGE` = direct (possibly stale) read + converge via the delivery model |
| `…profile.update-type-mismatch` | `REJECT` | T-0216: a request for an `MDUpdateType` the delivery model does not offer is rejected (`281=6`); `VENUE_MODEL_WINS` accepts it and serves the venue's mode |
| `…profile.entry-types` | `HONOUR_REQUEST` | T-0216: the request's `MDEntryType` list decides content (book, trades); `IGNORE_REQUEST` serves the book and every trade print to everyone |
| `…profile.slow-consumer` | `RESYNC_AFTER_DROP` | T-0216: after a dropped frame, one resync `35=W`; or `DISCONNECT`; or `CLIENT_RECOVERS` (nothing) |
| `…profile.recovery-mode` | `RESUBSCRIBE` | `RESUBSCRIBE` (client re-issues `35=V`); `PERIODIC_SNAPSHOT` (periodic full `35=W` — the `RptSeq` is the rejoin point); `REPLAY` (**deferred** — logs a warning and falls back to `RESUBSCRIBE`; tracked in the replay follow-up) |

**Delivery models** (`…profile.delivery-model`, selected at wiring time — the RFQ-strategy pattern). The convergence invariant (a subscriber never permanently diverges from the committed book) holds for every model marked ✓:
- `EVENTUALLY_CONSISTENT` (default) — initial snapshot + event-driven fan-out + periodic convergence refresh. ✓
- `AUTHORITATIVE_ON_SUBSCRIBE` — initial snapshot + event-driven fan-out + keep-highest-seq guard, no periodic refresh (for venues where every change reliably reaches the subscriber).
- `SNAPSHOT_ONLY` — `35=W` only (initial + event-driven + convergence); the `35=X` incremental stream is suppressed. ✓
- `INCREMENTAL_ONLY` — initial `35=W` then `35=X` deltas only; post-initial snapshot fan-out and the periodic refresh are suppressed. Gap recovery is the subscriber's responsibility.
- `PERIODIC_FULL` — every full-refresh subscriber receives a full `35=W` on the refresh cadence regardless of lag (`broadcastFullSnapshots`); the `35=X` stream is suppressed. ✓

Gating lives in `MdFixEventDispatcher.setDeliveryModel(...)` (suppresses `dispatchIncrementalRefresh` / the `dispatchSnapshotFullRefresh` fan-out per model; the initial-snapshot drain is never gated) and in `MdFixAcceptorBridge.convergeSnapshots()` (routes to laggard-convergence vs full-broadcast).

**Deferred to follow-ups** (knob present + default-safe; behaviour split out per #167's "land the core" decision): **latency injection** (needs a hot-path `FrameSlot`/writer not-before delay) and **`REPLAY` recovery** (needs a bounded per-instrument event ring + a client recovery-request protocol).

## Delivery contract and slow consumers (T-0216)

The contract (what each kind of subscriber receives, per event and per delivery model) is specified in `api-contracts.md`, "Market Data Delivery Contract". How the code follows it:

- **`SubscriberSnapshot`** carries the mode the subscriber is served in (`incremental()`) and its content bits (`CONTENT_BOOK`, `CONTENT_TRADE_PRINTS`, `CONTENT_TRADE_IN_SNAPSHOT`). `MdFixAcceptorBridge.onSubscribeArtio(…, incremental, entryTypes)` derives both from the request and the profile: `MarketDataProfile.effectiveIncremental` (the request when the delivery model offers it, otherwise the venue's mode) and `MdRequestedEntryTypes.contentFor`.
- **Rejects** are decided in `MdArtioRequestAdapter.onSubscribe` before the bridge is called: `MdRequestedEntryTypes.acceptable` → `281=8`, `MarketDataProfile.offers` with `UpdateTypeMismatch.REJECT` → `281=6`. `MdArtioSessionHandler` collects the `269` values of `NoMDEntryTypes` into a bit set.
- **`MdFixEventDispatcher.dispatchIncrementalRefresh`** (a book change published as a delta): incremental subscribers get the `35=X`; full-refresh subscribers get a `35=W` read from the `SnapshotEventSource` (once per dispatch), guarded by the keep-highest-sequence rule. `dispatchSnapshotFullRefresh` (a full-book event) goes to every book subscriber. `dispatchTradePrint` sends the `35=X` only to subscribers with `CONTENT_TRADE_PRINTS`, and a trades-only `35=W` to a full-refresh subscriber without `CONTENT_BOOK`.
- **Snapshot variants.** A `35=W` differs per subscriber (levels or not, last trade or not), so the dispatcher keeps up to three bodies per plugin per dispatch (`snapVariantBuffer[variant][plugin]`), each encoded lazily and at most once, through `SnapshotVariantView`, which narrows the event. The last trade per instrument is remembered by the bridge in `onTrade` and exposed on `SnapshotEvent.lastTradeId/Price/Quantity`.
- **Dropped frames.** A frame is dropped in two places: `MdFixEventDispatcher.offerBody` (writer queue full or slot pool empty, MD dispatch thread) and `MdArtioFixWriter.processSlot` (`Session.trySend` returned a negative position, writer thread). Both call `SubscriberSnapshot.recordDroppedFrame`, which sets a volatile marker. The dispatcher acts on the marker (`handleDroppedFrames`) the next time it fans out to that subscriber, and in `serviceDroppedFrames`, which the bridge runs every 20 ms from `convergeSnapshots()` so a quiet instrument is covered. Under `DISCONNECT` the dispatcher only names the session; `MdFixAcceptorBridge.drainSlowConsumerDisconnects()` calls `Session.requestDisconnect()` on the MD library poll thread, which owns the sessions.

**The upgrade rule that was removed.** Before T-0216 an incremental subscriber with any frame still queued (`pendingFrames > 0`) was sent a `35=W` in place of the `35=X`. That rule came from the one-slot design in `substrate-refactor-design.md` §5, where the snapshot *replaces* the queued delta and bounds memory. The implementation is an SPSC queue per writer: the snapshot was appended behind the queued frames, so it saved nothing, and under ordinary load (two events arriving before the writer thread woke) it turned much of an incremental stream into snapshots. No measurement was needed to see that the rule could not meet its purpose; it is replaced by resync-after-drop, which sends a snapshot only when something was actually lost. `pendingFrames` remains as a counter.

**Delivery-model gating after T-0216.** `SNAPSHOT_ONLY` no longer returns early from `dispatchIncrementalRefresh`: every subscriber of such a venue is a full-refresh subscriber, so a delta reaches it as a `35=W` (before, it reached it only through the periodic convergence refresh). `PERIODIC_FULL` and conflation still suppress event-driven fan-out.

## Dependencies on Other Features

- **F-005 (FIX Session)** — REQUIRES. `MarketDataAcceptor`, the existing `com.soliscode.market.api.Session` record, the QFJ acceptor / session machinery, and the existing per-session FIX header framing (BeginString, BodyLength, MsgSeqNum, SenderCompID, TargetCompID, SendingTime, CheckSum, MDReqID substitution) are reused unchanged. `SessionDialectResolver` and `QfjMdRequestView` are new F-005-shaped classes living in `market-session`, called by `MarketDataAcceptor` — these are the only cross-module calls introduced by F-038 between session and marketdata, and they go through `market-api` types (`Session`, `MdRequestView`, `PluginManifest`) only.
- **F-026 (Incremental Market Data)** — STRANGLES. F-026's body-encoder seam is the cut site; `DeltaEncoder` / `SnapshotEncoder` are relocated *into* `Fix44StandardPlugin` (logically — they retain their original packages until MIG-5 preconditions are met for pure-removal). F-026's `IoThread` pool, slot-coalesce, MDReqID substitution, entitlement model, and `RptSeq` sourcing (`DepthCacheEntry.lastSequenceNumber`) are untouched at the wire level. The coalesce upgrade path now goes through the plugin SPI per §7.2 Tier 1 T1-7.
- **F-037 (SBE Market Data Feed)** — PARALLEL SPI prior art (ADR 030). F-038's FIX MD SPI is the FIX-shaped sibling. Two SPIs share only upstream data (`DepthCacheStore`, matching events). F-037 Rule CO-1 ("FIX MD is unchanged by F-037") is **superseded** by F-038's MIG-1 — F-037 requirements need a follow-up cross-reference note (tracked as a Tier 3 doc-pass item per design Change Log).
- **F-013 (Market-Data Failover)** — FORWARD REFERENCE. F-038 plugin-local extension state (SUB-2) is not replicated across failover in v1; standby market-data process loads the plugin registry at process startup (per §4.2.1 HA standby lifecycle) so cold-start latency is zero on lease acquisition, but plugin-local state is rebuilt only via post-failover subscriber re-logon. F-013 will need to address replication if HA-preserved dialect-extension state becomes a requirement.
- **F-014 (Session-Layer Recovery)** — INTERACTS, OUT OF SCOPE for v1. The HA model that replicates session-layer state will need to extend to plugin-local extension state if/when dialect-extension state must survive failover.
- **T-0104 (`DepthCacheSnapshotProvider`)** — REQUIRES. F-038 holds one provider, owned by `MdFixEventDispatcher`, used on the matching dispatch thread only — strictly satisfying T-0104's flyweight-not-shared contract.

## Change Log

### 2026-05-19 — post-Phase-1 doc reconciliation

Closing-pass reconciliation between this document and what actually shipped in T-0106. No design change — text-only updates to bring the tech-design in line with the implementation:

- **`*BodyEvent` → `*Event` rename** propagated throughout: `SnapshotBodyEvent` → `SnapshotEvent`, `IncrementalRefreshBodyEvent` → `IncrementalRefreshEvent`, `TradePrintBodyEvent` → `TradePrintEvent`, `SecurityStatusBodyEvent` → `SecurityStatusEvent`, `SystemEventBodyEvent` → `TradingSessionStatusEvent`. The SPI method `encodeSystemEventBody` was likewise renamed to `encodeTradingSessionStatusBody` so the verb matches the event type.
- **Class-name alignment with F-037's `Md{Format}…` convention**: `FixMdPluginSpi` → `MdFixFormatPlugin`, `FixMdPluginRegistry` → `MdFixPluginRegistry`, `FixMdEventDispatcher` → `MdFixEventDispatcher`, `FixMdSubscriptionRegistry` → `MdFixSubscriptionRegistry`, `FixMdSessionSink` → `MdFixSessionSink`, `FixMdWriter` / `FixMdWriterPool` → `MdFixWriter` / `MdFixWriterPool`. The actuator contributor was renamed `MdPluginsInfoContributor` → `MdFixPluginsInfoContributor` to avoid collision with the upcoming SBE counterpart that T-0107 will produce. `Fix44StandardPlugin` / `FixTagWriter` keep their `Fix` prefix — those are implementation classes, not the format-agnostic SPI surface that needs cross-format consistency.
- **`MdFixProperties` cleanup**: dropped three nested records that the original draft listed but the implementation never required:
  - `SessionEntry(String formatId)` — its senderCompId → formatId role is served directly by a flat `Map<String,String> dialects`.
  - `Migration(boolean f026CompatDefault)` — replaced by the configurable top-level `defaultDialect` property. Same fallback semantic, but generalised to any plugin formatId; the prior hard-coded `fix.4.4.standard` was a strangler-fig hack.
  - `Dictionary(String validationStrictness, int loadTimeoutSeconds)` — the validation-strictness knob and load-timeout were not needed once the registry's strict-by-default `DataDictionary` parse was in place.
  - `PluginEntry(boolean enabled, …)` — the `enabled` per-plugin flag was not implemented; `PluginEntry` carries only `Map<String,String> config`.
- **`SessionDialectResolver` signature**: replaced `boolean compatDefault44` constructor arg with `@Nullable String defaultFormatId`. The resolver is now runtime-mutable (`ConcurrentHashMap` backing + `volatile` default) so `MembershipService.addSession` / `updateSession` / `removeSession` / `setDefaultDialect` calls take effect at the next Logon without venue restart. Documented the new `addMapping` / `updateMapping` / `removeMapping` / `setDefaultDialect` / `defaultDialect()` / `mappingTable()` methods.
- **Configuration reference table** rewritten to match the as-shipped keys: removed the deprecated `market.md-fix.migration.f026-compat-default`, `dictionary.validation-strictness`, `dictionary.load-timeout-seconds`, `sessions.<senderCompId>.format-id`, `plugins.<formatId>.enabled`, `max-subscribers-per-plugin` keys; added `market.md-fix.default-dialect`, `market.md-fix.admin-pipeline.queue-capacity`, `market.md-fix.admin-pipeline.per-plugin-pool-capacity`. Updated the `enabled` default from `true` to `false` (the as-shipped dormant-by-default policy).
- **Spring bean method names** in `MdFixConfiguration`: `fixMdPluginRegistry` / `fixMdEventDispatcher` / `fixMdSubscriptionRegistry` renamed to `mdFixPluginRegistry` / `mdFixEventDispatcher` / `mdFixSubscriptionRegistry` to match the types they produce (Spring bean names are user-observable via actuator).
- **Boot-sequence step 5** updated to reference the new `defaultDialect` resolver wiring.

This is a documentation-only pass — no source code changes accompany this entry.

### 2026-05-18 — market-api JDK-only adapter pass

P1 implementation surfaced a conflict between the initial SPI signatures and `market-api`'s invariant (`market-api/pom.xml`: "No external dependencies: market-api depends only on the JDK"). The first draft of the SPI referenced `quickfix.Message` (on `parseDialectMdReqExtensions`), `quickfix.DataDictionary` (on `StartupContext`), and three types that don't exist in the codebase (`SessionRef`, `OptionalChar`, `DepthCacheEntrySnapshot`). Revised the design to keep the entire SPI compilable against `market-api` alone:

- **`Session` (existing)** replaces the fictitious `SessionRef`. The `com.soliscode.market.api.Session` record (`targetCompId`, `senderCompId`, `firmId`, `sessionType`, `allowedInstrumentIds`, ...) already serves as the canonical session-identity value and is JDK-only.
- **`BookChanged` (existing)** replaces the fictitious `DepthCacheEntrySnapshot`. The existing `com.soliscode.market.api.BookChanged` interface already exposes a level-indexed read view of bid/ask prices and quantities — exactly the shape a `MarketDataSnapshotFullRefresh` encoder needs. The dispatcher's `DepthCacheSnapshotProvider` flyweight is rebadged to project `BookChanged`.
- **`OptionalInt` (JDK)** replaces the non-existent `OptionalChar`. `SnapshotEvent.haltStatus()` now returns `OptionalInt`; the encoder casts back to `char` when emitting FIX tag 326.
- **`MdRequestView` (new, market-api)** is a JDK-only typed adapter interface over an inbound `35=V` — exposes `mdReqId()`, `subscriptionRequestType()`, `marketDepth()`, `mdUpdateType()`, plus tag-by-tag accessors (`hasField`, `getString`, `getInt`, `getChar`). `QfjMdRequestView` in `market-session` adapts a parsed `quickfix.Message` to this surface and is the only place QFJ appears in the per-call API surface.
- **`MergedFixDictionary` (new, market-api)** is a JDK-only view of the merged FIX dictionary — exposes `formatId()`, `xmlBytes()`, and diagnostic counters. Plugins that want a parsed `quickfix.DataDictionary` construct one in `start()` from the XML bytes (one-time boot cost). The internal `EffectiveDictionary` record in `market-marketdata` is renamed to `MergedDictionaryXml` to avoid the name clash; a new `QfjMergedFixDictionary` adapter in `market-marketdata` wraps the XML record and the pre-parsed `quickfix.DataDictionary` (which the platform still keeps for `Session.setDataDictionary` at onLogon).

Rationale: third-party plugin jars must compile against `market-api` alone (matching the `BookDelta` / `BookChanged` precedent from F-026). Allowing QFJ types on the public SPI would force a transitive QFJ dependency onto every plugin author — including ones targeting non-FIX-MD wire formats. The thin adapter pattern keeps the platform side (which already runs QFJ) free to use QFJ internally while leaving the SPI engine-agnostic.

Module-impact deltas: `market-api` gains `MdRequestView` and `MergedFixDictionary`. `market-session` gains `QfjMdRequestView`. `market-marketdata` gains `QfjMergedFixDictionary`; its internal `EffectiveDictionary` record is renamed to `MergedDictionaryXml`. No system-design document required updating — these are implementation-level adapter types that the language-agnostic design did not pin.

### 2026-10-07 — T-0216 delivery contract

- New section "Delivery contract and slow consumers (T-0216)"; three rows added to the profile key table.
- The `pendingFrames > 0` snapshot upgrade is removed in favour of resync-after-drop.
