# ADR 036 — Pluggable order-entry FIX dialect SPI

**Status:** Accepted (2026-06-11) — design; implementation tracked in F-040 (T-0180…T-0183).

## Context

F-038 (ADR-029/030/031/034/035) made **market-data** FIX dialects pluggable: a
`MdFixFormatPlugin` SPI, a `ServiceLoader`-discovered registry, per-session
dialect binding via `SessionDialectResolver`, and dialect plugins that emit raw
FIX bytes which the platform frames. FIX 4.4 and FIXT.1.1 / FIX 5.0 SP2 both run
as plugins on one acceptor.

The **order-entry / session** layer has no such seam — it is hardwired to FIX 4.4:

- **Inbound** (`ArtioFixTranslator` + `ArtioFixDecoders`): an `OtfParser`
  tag-walk with **hardcoded FIX 4.4 tag numbers** (11, 38, 40, 44, 54, 55, 59, …)
  and **hardcoded wire-value mappings** (`FIX_TIF_*`, `FIX_ORDTYPE_*`,
  `FIX_SIDE_*`) → a `MatchingCommand`.
- **Outbound** (`ArtioExecutionReportBuilder`): uses Artio's **generated FIX 4.4
  codec** (`ExecutionReportEncoder`) with hardcoded ExecType/OrdStatus chars and
  a fixed price scale.
- `BeginString="FIX.4.4"` literals appear in the composite session key.
- Pre-trade checks (`PreTradeValidator`) and `OrderContextStore` already operate
  on **translated domain commands** — they are dialect-agnostic and stay put.

ADR-034 deferred order-entry FIXT.1.1 explicitly, naming Artio **FIX 5.0
app-codec generation** as the cost driver. This ADR resolves that and makes
order-entry FIX versions/dialects pluggable, mirroring F-038.

## Decision

### 1. Codec strategy: raw plugin-emitted bytes + OTF inbound decode — NOT per-dialect Artio app-codec generation

A dialect plugin owns its **application-message wire format directly**: it
**decodes** inbound application messages by an OTF tag-walk (as the FIX 4.4 path
already does) and **encodes** outbound application bodies as raw bytes (as every
F-038 MD plugin already does). The platform never generates per-dialect Artio
application codecs.

The **session/transport layer stays on Artio's session codecs** (Logon,
Logout, Heartbeat, TestRequest, ResendRequest, SequenceReset, seq-num
management, store-and-forward replay) — FIX.4.4 and FIXT.1.1 session dictionaries
registered via `overrideAcceptorFixDictionary`, exactly as the MD acceptor does.
Only the **application** messages (`35=D/F/G/q` inbound, `35=8/9/j` outbound) are
plugin-owned. This is the same session-vs-application split ADR-034 chose for
market data.

**Rejected: per-dialect Artio app-codec generation** (a `FIX42.xml`/`FIX50SP2.xml`
codec-gen run per dialect, plugins using generated `*Encoder`/`*Decoder`). Why:

- It **is** the cost driver ADR-034 deferred order-entry FIXT.1.1 to avoid.
- The OE inbound path is **already** an OTF tag-walk — generated decoders were
  never used inbound. Only one direction (outbound exec-report) uses a generated
  encoder today, so "keep generated codecs" buys almost nothing and still needs
  the cost-driver codegen for the new dialects.
- Generated Artio app-encoders hardcode `BeginString` (the T-0034
  `INCORRECT_BEGIN_STRING` trap) and pull a build-time codegen step per dialect,
  fighting NFR N-08 (a new dialect should be a **new jar**, no changes to other
  modules / no new codegen wiring).
- Raw bytes are **proven** on the MD side and give the plugin full control of the
  wire (required for strict reference-implementation conformance, per the
  constitution goal and ADR-035).

Trade-off accepted: hand-rolled encode/decode per dialect (vs. generated
type-safe codecs), and loss of Artio's codec-level validation — already the
posture on the MD path (`messageValidationStrategy=none()`), mitigated by the
wire-diff parity test (§5) and per-dialect unit tests.

### 2. SPI is bidirectional and translation-only

The order-entry SPI is the **bidirectional** analogue of `MdFixFormatPlugin`
(which is outbound-only). It stays **translation-only** (ADR-029 principle): the
plugin owns dialect-specific *translation*; the platform owns session machinery,
order context, validation, and dispatch.

`OeFixFormatPlugin` (working name), in `market-api` (`com.soliscode.market.api.fixoe.spi`):

```
OePluginManifest manifest();          // formatId, schemaVersion, beginString,
                                      // Optional<applVerId>, Optional<extendsBase>, maxBodyBytes
InputStream     dictionarySource();   // session-layer Artio dictionary + tooling schema
void            start(OeStartupContext ctx);
void            stop();

// Inbound: FIX application bytes -> dialect-agnostic decoded view (OTF tag-walk).
// The plugin maps dialect tag numbers + wire values to domain enums; it does NOT
// build the MatchingCommand, touch OrderContextStore, or run pre-trade checks.
boolean decodeApplicationMessage(long msgType, DirectBuffer buf, int offset, int length,
                                 OeRequestSink sink);

// Outbound: dialect-agnostic event view -> raw application body bytes.
int encodeExecutionReportBody(OeExecReportView view, byte[] out, int offset);
int encodeOrderCancelRejectBody(OeCancelRejectView view, byte[] out, int offset);
int encodeBusinessRejectBody(OeRejectView view, byte[] out, int offset);

// Dialect capabilities (which messages/fields this version supports).
OeCapabilities capabilities();
```

- **Inbound seam** — `OeRequestSink` receives a reusable, dialect-agnostic
  flyweight (`OeNewOrderView` / `OeCancelView` / `OeCancelReplaceView` /
  `OeMassCancelView`) carrying **domain enums** (`Side`, `OrderType`,
  `TimeInForce`, `PegType`) and scaled-long prices. The platform's translator
  turns the flyweight into a `MatchingCommand`, runs `PreTradeValidator`, consults
  `OrderContextStore`, and dispatches — all **unchanged and dialect-agnostic**.
- **Outbound seam** — the platform hands the plugin an `OeExecReportView` (domain
  `ExecType`/`OrdStatus` + the `OrderContext`); the plugin emits the body bytes;
  the platform **frames** (`8=<beginString>` … `35=8` header + body + `10=`
  trailer, via an `OeArtioFixFramer` mirroring `MdArtioFixFramer`) and sends via
  `Session.trySend(buffer, …, seqNum, msgType)`. Artio's session still allocates
  seq-nums and replays stored messages on ResendRequest.

### 3. Negotiation reuses the F-038 infrastructure

Order entry reuses `SessionDialectResolver.resolveAtLogon` (DIA-2..5) and the
`SessionLayerFeature` gate verbatim:

- An **order-entry `AuthenticationStrategy`** (parallel to MD's
  `MdLogonAuthenticationStrategy`) that **composes** the existing password
  `OrderEntryAuthenticationStrategy` with dialect resolution: on Logon read
  `BeginString` + (FIXT.1.1) `DefaultApplVerID(1137)`, resolve the `formatId`,
  reject with `Logout(35=5)` on DIA-4/DIA-5 mismatch.
- **Per-session codec binding**: the resolved `formatId` is stored on the session;
  the acceptor (`ArtioMarketAcceptor`) selects the bound plugin per inbound message
  and per outbound exec-report, replacing the single hardcoded translator/encoder.
- The composite session key is composed from `manifest.beginString()`, removing
  the hardcoded `"FIX.4.4"` literal.
- Per-message `ApplVerID(1128)` handling (DIC-4, `SessionRejectReason=18`) on the
  order-entry path for FIXT sessions, reusing the MD validator pattern.

### 4. Dialect set + capability gating

Three reference plugins ship: `fix.4.4.oe.standard` (the strangler baseline),
`fix.5.0sp2.oe.standard` (FIXT.1.1 / FIX 5.0 SP2 — the ADR-034 deferral), and
`fix.4.2.oe.standard` (older-version clients). Dialects differ in supported
messages/fields (e.g. FIX 4.2 has no `OrderMassCancelRequest(35=q)` and an older
`ExecTransType(20)` exec-report model; FIX 5.0 SP2 has different TIF/enum
extensions). The plugin's `OeCapabilities` declares what it supports; an inbound
message/field the dialect does not support is **rejected cleanly** (BusinessReject
/ session reject), never silently mis-decoded.

### 5. Strangler-fig migration of the live FIX 4.4 path

Mirror ADR-031: extract the current FIX 4.4 order-entry path behind the SPI as
`fix.4.4.oe.standard` with **wire-diff parity** against the pre-strangler output,
no behaviour change. Inbound is a re-home (it is already an OTF tag-walk);
**outbound is the one real change** — `ArtioExecutionReportBuilder` moves from the
generated `ExecutionReportEncoder` to a raw-byte encoder. A wire-diff IT compares
framed output byte-for-byte against the generated-codec output (non-deterministic
fields — `SendingTime(52)`, `MsgSeqNum(34)`, generated `ExecID` — enumerated and
masked), the same parity discipline as ADR-031 AC-4.

### 6. Module boundaries + isolation

| Concern | Module / package |
|---|---|
| SPI interface, manifest, neutral views, capabilities | `market-api` — `com.soliscode.market.api.fixoe.spi` (peer of `api.fixmd.spi`) |
| Registry, `SafePluginProxy`, framer, reference plugins | `market-session` — `com.soliscode.market.session.fixoe` + `…fixoe.plugins.*` |
| Spring wiring (`OeFixConfiguration` / `OeFixProperties`), engine dictionary registration | `market-app` |
| Dialect resolution (`SessionDialectResolver`), feature gate (`SessionLayerFeature`) | reused as-is (`market-session.dialect`, `market-api.features`) |

`market-session` stays **Spring-free** (Spring confined to `market-app`). The
inbound decode runs on the Artio library poll thread; the outbound encode runs on
several sending threads, possibly at once, so it must be thread-safe, with any
reused state one per thread (amendment 4). Both are **allocation-free** (reusable
flyweight decode views, encode buffers of each thread), preserving the hot-path
constraint.

## Consequences

- Order-entry FIXT.1.1 / FIX 5.0 SP2 becomes feasible **without** Artio app-codec
  generation — the ADR-034 deferral is resolved.
- The architecture is symmetric with F-038 (one acceptor, `ServiceLoader`
  registry, `SessionDialectResolver`, raw-byte plugins) — shared mental model and
  shared negotiation infrastructure.
- One genuine refactor (outbound generated-codec → raw bytes) carries wire-parity
  risk, bounded by the §5 parity test.
- The order-entry acceptor registers multiple **session** dictionaries (FIX.4.4,
  FIXT.1.1, FIX.4.2) for the session protocol; **application** bytes are
  plugin-owned regardless.
- A new order-entry dialect is a **new jar + a `ServiceLoader` entry + a config
  mapping** — no changes to `market-matching`, `market-sequencer`, or the platform
  session machinery (NFR N-08).
- **Deployment & boot lifecycle** follow F-038's model — `ServiceLoader` discovery
  over the venue's class path and its plugin directory (third-party jars deployed via
  rebuild-in or the `market.plugins.directory` drop-in directory, compiled against the
  published `market-plugin-api` artifact: ADR 051, T-0413), fail-fast boot
  validation, the all-processes-identical-jars invariant for failover dictionary
  parity, and the single-classloader caveat. See F-040 `design.md` §10; the exact
  packaging guide is a tech-design deliverable.

## Related

- F-038 / ADR-029 (translation-only scope), ADR-030 (parallel SPIs), ADR-031
  (strangler-fig body-encoder seam), ADR-034 (FIXT.1.1 negotiation; deferred OE
  FIXT.1.1 — this picks it up), ADR-035 (FIX 5.0 SP2 MD conformance — the encode
  discipline to mirror for OE).
- F-040 feature folder: `docs/system-design/features/040-pluggable-order-entry-fix-dialects/`.
- Implementation: T-0180 (SPI + registry + 4.4 strangler), T-0181 (negotiation +
  per-session codec selection), T-0182 (FIX 5.0 SP2 OE), T-0183 (FIX 4.2 OE).

## Amendments

| # | Date | Task | Change |
|---|------|------|--------|
| 1 | 2026-10-07 | T-0180 (#180) | **SPI as built, and the FIX 4.4 strangler.** (1) `decodeApplicationMessage` takes a heap `byte[]`, not a `DirectBuffer`, so no Agrona type enters `market-api`; the platform copies an off-heap inbound buffer into a reusable array. (2) The inbound views carry **canonical order-entry codes** (`OeCodes`) and a presence flag per optional field instead of domain enums: the platform's validation depends on raw values and on absence (handling instruction, default time in force, the legacy market-on-open/close order types, sell-short sides, the execution-instruction text quoted in a reject), and it must stay platform-owned (§2, OEP-5). The plugin still owns every wire-value mapping. (3) `OeExecReportView` covers reject and order-status reports (`OrdRejReason`, `MassStatusReqID`, transaction time, the reduced reject shape). (4) Two plugins with the same format id fail boot even with different schema versions, because a session binds by format id alone. (5) The parity gate of §5 is `Fix44OeWireParityTest`, byte for byte with nothing masked; the generated-codec report path is kept as its reference. (6) Still on Artio's generated codecs, outside the SPI: `OrderMassCancelReport (35=r)`, the inbound `OrderMassStatusRequest (35=AF)`, RFQ and drop copy. Details: F-040 `design.md` §3.1 and §7. |
| 2 | 2026-11-29 | T-0181 (#181) | **Negotiation as built.** (1) The switch is a new `SessionLayerFeature` value, `OE_DIALECT_NEGOTIATION`, not `FIXT_1_1` (the user's decision), read once at start-up: a spare resolves a session as its Logon did when both processes started with the same value (this was for the spare that followed its active's sessions, removed by T-0513: a spare now has no session before its own Logons, ADR 056). (2) A credential failure is refused as before, with no `Logout`; only a dialect refusal carries `Text (58)` (the user's decision; NEG-2's as-built note), in a `Logout` of the Logon's own `BeginString`. (3) A dialect is bound only if the order-entry engine has a session dictionary for its `BeginString`: in T-0181 Artio's default (FIX 4.4) alone, so a FIXT.1.1 or FIX.4.2 dialect is refused (`UNSUPPORTED_DIALECT`) until T-0182 and T-0183 register theirs; §3's FIXT.1.1 and FIX.4.2 dictionaries are theirs to add. (4) The session key is composed from the session's `BeginString`, which the binding makes its dialect's, not from the manifest directly. (5) The binding is per Artio session id, made only for the order-entry library's sessions (drop-copy ids overlap), from the Logon's record of its connection, else kept across a hand-over without a Logon, else resolved. Details: F-040 `design.md` §6.1. |
| 3 | 2026-11-30 | T-0182 (#182) | **FIX 5.0 SP2 as built.** (1) `fix.5.0sp2.oe.standard` is built and registered; FIX 4.4 is still the default. Without session replication, the order-entry engine has Artio's FIXT.1.1 dictionary beside FIX 4.4's, and only ApplVerID 9 can be bound. With replication it had FIX 4.4's alone, until #491; T-0513 removed session replication, so every order-entry engine has both (ADR 056, section 7). (2) The engine and the library write `DefaultApplVerID (1137) = 9` on every FIXT.1.1 Logon, so it no longer comes from each connection's dialect. (3) Each version has its own session (ADR 052), and an order-entry session's version is its key's, not `Session.beginString()`. (4) A session whose version is not its dialect's is refused, instead of getting the default dialect. With no Logon record and no kept binding, it gets its participant's current dialect. (5) The plugin interfaces are 2.0.0 (ADR 051), with types for the codes. A dialect says what it does not take through `problem()`, and the platform decides and answers. (6) The messages outside the dialects, RFQ's among them, are sent by `OeOutboundSender.sendEncoded`, which adapts and frames them for FIXT.1.1 (it amends OQ-3). (7) Drop copy's `35=j` uses an instance of the FIX 4.4 dialect kept for it. A drop-copy session is refused on the order-entry port. (8) Pegs (#479) and short sales (#493) are refused on SP2. |
| 4 | 2026-12-01 | T-0487 (#487) | **Mass cancels on both FIX versions.** (1) `OeMassCancelView.side()` is an `OeMassCancelSide`, parsed once, and `OeRequestProblem.Kind.MALFORMED_FIELD` is new (plugin API 3.0.0). (2) The FIX 4.4 dialect now finds problems, but only on a mass cancel. It reads that message to its end with the walk that SP2 uses, with its own data fields, and refuses a malformed field (the user's decision). SP2 skips one. (3) Both dialects share one mass cancel decoder, and each has its own list of refused fields. (4) The platform checks the type's state before `problem()`. It also refuses a side other than buy or sell that a dialect passes on, and leaves out an unsupported value of more than 64 characters, or with a field separator. (5) The contract says what `OeMassCancelView.problem()` must refuse, so that no plugin cancels too much: an empty name of the instrument, and any narrowing field the view does not have. The platform reads the view during its callback. (6) The contract said that encoding runs on the matching-event path. It runs on several threads, possibly at once, so the encode methods must be thread-safe, and their views are valid only during the call (the user's decision: text only, for every report). (7) A report view's `ClOrdID` is empty, not `NONE`, when the request had none. Feature 040 §6.3 and Rules MC-1 to MC-6. |
