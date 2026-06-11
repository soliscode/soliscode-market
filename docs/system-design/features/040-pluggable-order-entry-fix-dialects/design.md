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
boolean decodeApplicationMessage(long msgType, DirectBuffer buf, int offset, int length,
                                 OeRequestSink sink);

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
  read-only flyweights carrying **domain enums** (`Side`, `OrderType`,
  `TimeInForce`, `PegType`) + scaled-long prices + identifiers. The plugin sets
  these from its dialect tags/wire-values; the platform reads them.
- `OeExecReportView` / `OeCancelRejectView` / `OeRejectView` — read-only views the
  platform fills from a `MatchingEvent` + `OrderContext`; the plugin reads them and
  emits dialect bytes (its own ExecType/OrdStatus chars, tag set, price scale).
- `OePluginManifest`, `OeCapabilities`, `OeStartupContext` — peers of the
  `api.fixmd.spi` equivalents.

The plugin is a pure translator: dialect ⇄ domain. Everything stateful
(`OrderContextStore`, `PreTradeValidator`, dispatch, session protocol) is platform-owned
and untouched (DEC-3 / MIG-3).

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

## 10. Threading & allocation

- Inbound decode: Artio library poll thread; reusable flyweight views; no
  per-message heap allocation.
- Outbound encode + frame: matching-event path; reusable encode/frame buffers.
- Per-session codec binding is a cheap index lookup; no per-message map allocation.
- The platform's `OrderContextStore` / `PreTradeValidator` / dispatch are unchanged
  and remain on their existing threads.

## 11. Open questions (resolve during implementation)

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
