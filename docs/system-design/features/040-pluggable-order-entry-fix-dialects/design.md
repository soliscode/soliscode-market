# Feature 040 — Pluggable Order-Entry FIX Dialects: Design

> See [requirements.md](requirements.md) for the rules (OEP, DEC, ENC, NEG, CAP, MIG, MOD) and acceptance criteria this design satisfies.
> Architectural decision recorded in [ADR-036](../../system/decisions/036-order-entry-fix-dialect-spi.md).
> Java implementation detail (concrete class names, dictionary file layout) lives in `docs/tech-design/features/040-*.md` (generated when implementation starts).

---

## 1. Summary

F-040 makes **order-entry** FIX versions/dialects pluggable — the bidirectional,
session-layer analogue of F-038. Every order-entry wire format the venue accepts
(FIX 4.2, FIX 4.4, FIXT.1.1 / FIX 5.0 SP2, future counterparty extensions) is a
plugin loaded at boot via `ServiceLoader`, addressed by a dotted `formatId`, and
bound to a session at Logon by the same `SessionDialectResolver` the MD path uses.

The load-bearing decision (ADR-036): **plugins own the application wire bytes
directly** — OTF tag-walk inbound, raw-byte encode outbound — and the **session
protocol stays on Artio's session codecs**. No per-dialect Artio application-codec
generation. This is the same session-vs-application split ADR-034 chose for market
data, and it sidesteps the precise cost driver (Artio FIX 5.0 app-codec
generation) that ADR-034 named when it deferred order-entry FIXT.1.1.

## 2. Why raw bytes, not generated codecs

The order-entry path is **already half-way there**: inbound decode is an
`OtfParser` tag-walk over hardcoded FIX 4.4 tags (`ArtioFixDecoders` /
`ArtioFixTranslator`) — generated Artio decoders were never used inbound. Only
outbound exec-report uses a generated `ExecutionReportEncoder`. So the choice is
not "keep generated codecs vs. rewrite", it is "generate codecs for two *new*
dialects (the deferred cost) vs. finish the OTF/raw-byte approach already in use".
Raw bytes win on every axis that matters here: no per-dialect codegen, dialects
are self-contained jars (N-08), full wire control for strict conformance
(ADR-035 discipline), and no generated-encoder hardcoded-`BeginString` trap
(the T-0034 bug). The cost — hand-rolled encode/decode and no codec-level
validation — is the posture the MD path already runs with, bounded by wire-diff
parity (§7) and per-dialect tests.

## 3. SPI shape (bidirectional, translation-only)

`OeFixFormatPlugin`, in `market-api` `com.soliscode.market.api.fixoe.spi`:

```
OePluginManifest manifest();          // identity (OEP-3)
InputStream      dictionarySource();  // session-layer Artio dictionary + tooling schema
void             start(OeStartupContext ctx);
void             stop();
OeCapabilities   capabilities();      // supported msg types + optional features (CAP-1)

// INBOUND — OTF tag-walk -> dialect-agnostic flyweight via the sink (DEC-1/2)
boolean decodeApplicationMessage(long msgType, byte[] buf, int offset, int length,
                                 OeRequestSink sink);   // heap array: no Agrona type in market-api

// OUTBOUND — dialect-agnostic event view -> raw body bytes (ENC-1)
int encodeExecutionReportBody(OeExecReportView view, byte[] out, int offset);
int encodeOrderCancelRejectBody(OeCancelRejectView view, byte[] out, int offset);
int encodeBusinessRejectBody(OeRejectView view, byte[] out, int offset);
```

**Neutral boundary types** (also in `market-api`, so the plugin never sees session
internals):
- `OeRequestSink` — receives one of the reusable decoded views below; the
  platform implementation builds the `MatchingCommand`.
- `OeNewOrderView` / `OeCancelView` / `OeCancelReplaceView` / `OeMassCancelView` —
  read-only flyweights. Enumerated fields (side, order type, time in force, peg price
  type, handling instruction) carry the **canonical order-entry codes** of `OeCodes`,
  which the plugin maps its dialect's wire values to; every optional field has a
  `has*()` presence flag; prices are scaled longs. `OeCancelReplaceView` extends
  `OeNewOrderView` with the original order id. See §3.1 for why these are canonical
  codes and not domain enums.
- `OeExecReportView` / `OeCancelRejectView` / `OeRejectView` — read-only views the
  platform fills from a `MatchingEvent` + `OrderContext`; the plugin reads them and
  emits dialect bytes (its own ExecType/OrdStatus chars, tag set, price scale).
- `OePluginManifest`, `OeCapabilities`, `OeStartupContext` — peers of the
  `api.fixmd.spi` equivalents.

The plugin is a pure translator: dialect ⇄ domain. Everything stateful
(`OrderContextStore`, `PreTradeValidator`, dispatch, session protocol) is platform-owned
and untouched (DEC-3 / MIG-3).

### 3.1 As built (T-0180)

Three points of the sketch above changed during implementation, each to keep the FIX 4.4
strangler behaviour-identical:

- **Inbound views carry canonical codes and presence flags, not domain enums.** The
  platform's validation needs more than a domain value: it rejects on a handling
  instruction other than "automated", distinguishes an absent time in force (default
  DAY, or the original order's on a replace) from a zero one, checks the legacy
  market-on-open/close order-type letters against the time in force, gates sell-short
  sides by feature, and quotes the raw execution-instruction text in its reject. A
  domain-enum view loses all of that. So the plugin maps wire values to `OeCodes` (the
  canonical code space, numerically the FIX 4.4/5.0 values, so those dialects map by
  identity), passes an unmappable value through unchanged, and the platform keeps every
  validation and reject text (OEP-5, DEC-3). No dialect wire constant is left in the
  platform's order path (DEC-2).
- **Outbound report views cover the reject and status shapes.** `OeExecReportView` also
  carries `OrdRejReason`, `MassStatusReqID`, a transaction time, and flags for a reject
  of an order the venue never accepted (no order details; client order id and symbol only
  if the request had them), plus `OeExecType.ORDER_STATUS`. The report's side is a
  canonical code, so a reject can echo the request's side.
- **Duplicate format ids fail boot, whatever their schema version.** A session binds to a
  dialect by format id alone, so a second schema version of a loaded format would
  silently replace the first.

**Sending.** `OeOutboundSender` (in `market-session` `...session`) asks the plugin for
the body, frames it with `OeArtioFixFramer` and sends through
`SessionOutboundWriter.sendNextInSequence`, which reads the next sequence number, frames
and sends under the session's send lock. Each sending thread has its own buffers.

**Not behind the SPI (unchanged, still on Artio's generated codecs):**
`OrderMassCancelReport (35=r)`, the inbound `OrderMassStatusRequest (35=AF)`, the RFQ
messages and drop copy (OQ-3). The acceptor's pre-scan that echoes the client order id,
symbol and side on a reject still reads those four tags itself, because it runs before
(and for messages other than) the dialect decode.

## 4. Inbound flow

```
Artio library poll thread
  ArtioMarketAcceptor.onMessage(msgType, buf, ...)
    -> codec = boundPluginFor(session)              // per-session binding (NEG-3)
    -> codec.decodeApplicationMessage(msgType, buf, ..., sink)   // OTF tag-walk (DEC-1)
         sink receives OeNewOrderView (domain enums)              // DEC-2
    -> platform translator: view -> MatchingCommand              // DEC-3 (unchanged)
    -> PreTradeValidator / OrderContextStore                     // DEC-3 (unchanged, dialect-agnostic)
    -> dispatch to matching
  (unsupported msgType/field -> codec signals reject -> platform sends 35=j / reject)  // DEC-4
```

## 5. Outbound flow

```
Matching-event path
  ExecutionReport build:
    platform fills OeExecReportView from MatchingEvent + OrderContext
    -> codec.encodeExecutionReportBody(view, bodyBuf, 0)         // raw bytes (ENC-1)
    -> OeArtioFixFramer.frame(bodyBuf, ..., beginString, seqNum) // header/trailer (ENC-2)
       (mirrors MdArtioFixFramer)
    -> Session.trySend(framed, ..., seqNum, msgType)             // Artio owns seqnum + resend replay
```

Both directions are allocation-free (ENC-3): reusable flyweight views inbound,
reusable encode + frame buffers outbound, matching the MD encoders.

## 6. Negotiation (reuses F-038 infra)

`SessionDialectResolver` and `SessionLayerFeature` are reused verbatim:

- **`OrderEntryLogonAuthenticationStrategy`** composes the existing password
  `OrderEntryAuthenticationStrategy` with `resolver.resolveAtLogon(senderCompId,
  beginString, defaultApplVerId)` (NEG-1/NEG-2). Password fail **or** dialect
  mismatch → `Logout(35=5)` + `Text(58)`.
- The resolved `formatId` → plugin index is bound to the session at Logon (NEG-3);
  `ArtioMarketAcceptor` looks it up per message.
- The order-entry Artio engine registers the **session** dictionaries
  (FIX.4.4 + FIXT.1.1 + FIX.4.2) via `overrideAcceptorFixDictionary`, mirroring
  `ArtioInfrastructureConfiguration`'s MD wiring; the **application** bytes are
  plugin-owned regardless.
- Per-message `ApplVerID(1128)` validation for FIXT sessions (NEG-4) reuses the MD
  `ApplVerIdValidator` pattern.
- Gated by a `SessionLayerFeature` flag (NEG-5); off ⇒ today's FIX-4.4-only path.

## 7. Strangler-fig migration (FIX 4.4)

Mirror ADR-031. `fix.4.4.oe.standard` re-expresses the live path:
- **Inbound** is a re-home — `ArtioFixDecoders`/`ArtioFixTranslator`'s tag-walk +
  wire-value maps move into the plugin behind `decodeApplicationMessage`; the
  platform-side command build + validation stay where they are.
- **Outbound** is the one real change — `ArtioExecutionReportBuilder` moves from
  the generated `ExecutionReportEncoder` to a raw-byte encoder.
- **Parity gate (MIG-2):** a wire-diff IT compares framed output byte-for-byte
  against the pre-strangler generated-codec output across the order-entry corpus;
  non-deterministic fields (`SendingTime(52)`, `MsgSeqNum(34)`, generated
  `ExecID(17)`) are enumerated and masked.
  *As built (T-0180):* `Fix44OeWireParityTest` (`market-session`) feeds both paths the
  same execution ids, sequence number, sending time and transaction time and compares
  the whole frame with **nothing masked**. It covers matching-event reports for every
  execution type across 27 order shapes, order-status and suspended reports, order
  rejects, cancel rejects and business rejects. The generated-codec path of
  `ArtioExecutionReportBuilder` is retained as its reference (and for the event-log
  catch-up reader, which uses it for its side effects only).
- **What the gate found.** Artio's generated encoder writes fields in the dictionary's
  message order, not the order the old builder called its setters in; writes decimals
  without trailing zeros (`100.5`, `100`, `0`); orders the header 35, 49, 56, 34, 52; and
  omits an empty optional string. The plugin and framer reproduce all four.
- **Two behaviours kept on purpose.** A cancel reject is sent only when the request had
  both a client order id and an original client order id (the generated encoder could
  not encode one without them, so nothing was sent). A cancel reject still reports
  `CxlRejResponseTo = 1` for a rejected cancel/replace, as before; correcting that is a
  wire change and is not part of the strangler.
  *Superseded by T-0214 (below).*
- **Intentional wire changes after the strangler (T-0214).** The cancel replies were then
  brought to FIX 4.4, on the plugin path and on the retained generated-codec reference
  alike, so the parity test still holds both equal:
  - the confirmation of a requested cancel gains `OrigClOrdID`:
    `…|37=<id>|11=CXL-1|17=…` becomes `…|37=<id>|11=CXL-1|41=ORD-1|17=…`
    (an unsolicited cancel is unchanged);
  - a cancel reject carries the request type, a reason code and the real order:
    `35=9|37=NONE|11=CXL-2|41=ORD-1|39=8|434=1|102=99|58=Order already terminal|` becomes
    `35=9|37=<id>|11=CXL-2|41=ORD-1|39=2|434=1|102=0|58=Order already terminal|`, and a
    rejected cancel/replace has `434=2`;
  - a cancel or cancel/replace request with no `ClOrdID` or `OrigClOrdID` is answered with a
    `BusinessMessageReject` (`380=5`) where nothing was sent before.
  The cause-to-reason mapping is in `api-contracts.md` ("OrderCancelReject content").
- **One difference.** A reject report echoes the request's side only when it is a digit
  `1`-`9`; any other byte now falls back to Buy, where the old code echoed the byte.

After T-0180, FIX 4.4 order entry runs through the SPI with identical wire output
— single-dialect, but the seam is real. T-0181 makes it multi-dialect; T-0182 /
T-0183 add the FIXT.1.1/5.0 SP2 and 4.2 dialects.

## 8. Dialect set + capabilities

| `formatId` | BeginString | ApplVerID | Notes |
|---|---|---|---|
| `fix.4.4.oe.standard` | FIX.4.4 | — | strangler baseline; full current feature set (35=D/F/G/q, peg, iceberg) |
| `fix.5.0sp2.oe.standard` | FIXT.1.1 | 9 | resolves the ADR-034 OE deferral; 5.0 SP2 enums/extensions; reference-conformant (ADR-035 discipline) |
| `fix.4.2.oe.standard` | FIX.4.2 | — | older clients; `ExecTransType(20)` exec-report model; no `35=q`; TIF/OrdType subsets — capability-gated (CAP-2) |

`OeCapabilities` lets the platform reject an unsupported message/feature cleanly
(DEC-4/CAP-1) instead of trial-decoding.

## 9. Module layout

```
market-api      com.soliscode.market.api.fixoe.spi   — OeFixFormatPlugin, OePluginManifest,
                                                        OeRequestSink, Oe*View, OeCapabilities (MOD-1)
market-session  com.soliscode.market.session.fixoe        — OeFixPluginRegistry, SafePluginProxy,
                                                             OeArtioFixFramer, the platform translator
                com.soliscode.market.session.fixoe.plugins.* — fix.4.4 / fix.5.0sp2 / fix.4.2 plugins
                com.soliscode.market.session.dialect         — SessionDialectResolver (reused)
market-app      com.soliscode.market.app.config           — OeFixConfiguration, OeFixProperties,
                                                             OrderEntryLogonAuthenticationStrategy,
                                                             engine dictionary registration
market-api      com.soliscode.market.api.features         — SessionLayerFeature (reused)
```

`market-session` stays Spring-free (MOD-2). New dialect = new jar + `ServiceLoader`
descriptor + config mapping (MOD-3 / N-08).

## 10. Plugin packaging, deployment & boot lifecycle

How a third-party codebase ships an order-entry dialect and how the venue loads
it. Mirrors F-038's deployment model; the exact packaging-guide specifics are
deferred to tech-design (a `third-party-plugin-guide.md`), as F-038 did.

### 10.1 Authoring (compile-only dependency on `market-plugin-api`)
A plugin author depends **only** on `market-plugin-api` (the versioned SPI artifact,
ADR 051; `market-api` before T-0413) at `provided` scope, and overrides
`pluginApiVersion()` with `PluginApiVersion.CURRENT` — they get `OeFixFormatPlugin`, `OePluginManifest`, the neutral views, and
`OeCapabilities`, never the engine. They implement the plugin, ship a FIX
dictionary XML as a classpath resource (`dictionarySource()`), and add a
`ServiceLoader` descriptor to their jar:

```
# META-INF/services/com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin
com.acme.fixoe.AcmeFix44OePlugin
```

### 10.2 Deployment onto the venue classpath
Discovery is `ServiceLoader.load(OeFixFormatPlugin.class, …)` over the venue's
class path and its plugin directory (ADR 051), so the plugin jar must be in one of them. `market-app` is a Spring Boot **fat jar**
(`spring-boot-maven-plugin repackage`), which gives two supported routes:

- **(a) Rebuild-in** — add the plugin jar as a `market-app` dependency and rebuild;
  it lands in `BOOT-INF/lib` and the default `JarLauncher` discovers it. Simplest;
  appropriate for venue-vendored dialects.
- **(b) Drop-in directory (no rebuild)** — name a directory in `market.plugins.directory`
  and place the plugin jar (plus its non-platform transitive deps) in it; at start-up
  the venue puts every `*.jar` there on one class loader, child of its own, and
  discovers the plugins through it. The plugin compiles against the published
  `market-plugin-api` artifact alone, and declares the plugin API version it was
  built against; the venue loads it only if that version is compatible with its own.
  This is the third-party drop-in path ([ADR 051](../../system/decisions/051-plugin-api-artifact.md),
  T-0413, which replaced the `PropertiesLauncher` route sketched here before).

### 10.3 Enablement & configuration
The operator enables and binds the dialect via the `market.oe-fix.*` namespace
(peer of `market.md-fix.*`):

```yaml
market:
  oe-fix:
    enabled: true
    default-dialect: fix.4.4.oe.standard
    dialects:
      ACMECLIENT: fix.4.4.acme          # SenderCompID -> formatId (DIA-1)
    plugins:
      fix.4.4.acme:
        enabled: true                   # default true; false keeps the plugin out of the registry
        config: { some-key: some-value } # opaque to the venue, handed to the plugin's start()
```

`plugins.<formatId>.config.enabled` (the form `market.md-fix` uses) is also honoured;
the explicit `enabled` wins when both are set. `market.oe-fix.enabled` defaults to
`true`: order entry cannot run without the registry.

Plugin-private configuration lives under `market.oe-fix.plugins.<formatId>.config.*`
and is delivered opaquely to the plugin via `OeStartupContext` at `start()` — the
venue does not interpret it. A dialect that introduces a **new `BeginString`
family** (e.g. FIXT.1.1, FIX.4.2) also needs its **session** dictionary registered
on the order-entry acceptor (`overrideAcceptorFixDictionary`); a same-family
dialect (e.g. `fix.4.4.acme`) reuses the FIX.4.4 session dictionary already
present.

### 10.4 Boot validation & lifecycle (fail-fast)
`OeFixConfiguration` discovers, filters by `enabled`, and validates **before any
session is accepted** — boot fails (the venue does not start) on any of:

- duplicate `(formatId, schemaVersion)` across loaded jars — ERROR naming **both**
  offending jars (OEP-3);
- `beginString`/`applVerId` inconsistency (FIXT.1.1 ⇒ `applVerId` required);
- malformed / unparseable dictionary XML — ERROR naming the offending plugin;
- a plugin throwing from `start()` — ERROR naming the plugin + exception; `stop()`
  is invoked best-effort on every already-started plugin before exit.

On success each plugin is wrapped in a `SafePluginProxy` and assigned a dense
index. At Logon, `SessionDialectResolver` binds the `SenderCompID` to the
`formatId`; the acceptor routes that session's decode/encode through the bound
plugin.

### 10.5 Operational invariants & caveats
- **Identical jars across all venue processes** — every process in a venue
  (primary + each standby, across topologies) MUST load the **identical**
  plugin-jar set. Divergent jars produce divergent effective dictionaries, so a
  standby could not reproduce the primary's wire output after failover. Enforcing
  jar parity across hosts is an operator-deployment concern (out of design scope),
  same as F-038.
- **Classloader isolation (v1)** — discovery uses the venue's class loader and one
  class loader for the whole plugin directory (ADR 051); there is no per-plugin classloader, so two plugins with conflicting transitive
  dependencies could collide. v1 relies on tightly-controlled in-tree plugins plus
  operator vetting of third-party jars; a per-plugin classloader is a future
  extension, not in scope.

## 11. Threading & allocation

- Inbound decode: Artio library poll thread; reusable flyweight views; no
  per-message heap allocation.
- Outbound encode + frame: matching-event path; reusable encode/frame buffers.
- Per-session codec binding is a cheap index lookup; no per-message map allocation.
- The platform's `OrderContextStore` / `PreTradeValidator` / dispatch are unchanged
  and remain on their existing threads.

## 12. Open questions (resolve during implementation)

- **OQ-1** — exact `OeRequestSink` shape: one polymorphic `accept(view)` vs.
  per-message-type sink methods. Lean per-type for allocation-free dispatch;
  settle in T-0180.
- **OQ-2** — whether `fix.4.4.oe.standard` and the others share an
  `AbstractStandardOeFormatPlugin` base for the version-stable tags (as F-038's
  `AbstractStandardMdFormatPlugin` does). Likely yes for 4.4↔5.0 SP2; 4.2 may
  diverge enough to stand alone. Settle in T-0182/T-0183.
- **OQ-3** — drop-copy / RFQ FIX messages (`35=R/S/Z/AJ`, `35=AE`) are out of
  F-040's initial scope (order entry `35=D/F/G/q` + reports only); open a
  follow-up if a dialect needs them pluggable.
