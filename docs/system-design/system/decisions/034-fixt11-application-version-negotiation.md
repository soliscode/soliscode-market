# ADR 034 — FIXT.1.1 / FIX-application-version negotiation via a market-data dialect plugin

**Status:** Accepted (2026-06-10) — design; implementation tracked in T-0034.

## Context

Real venues increasingly require **FIXT.1.1** as the session/transport layer with the
FIX application version negotiated separately (`DefaultApplVerID (1137)` on Logon,
`ApplVerID (1128)` per message), letting a client move to a newer application schema
(e.g. FIX 5.0 SP2) without changing the transport. T-0034 originally bundled this with
four other session-layer hardening concerns against a QuickFIX/J premise; QFJ is fully
retired (ADR-032 / T-0121) and the other four concerns were split to T-0170…T-0173.
This ADR covers **FIXT.1.1 / application-version negotiation only**, and it is the
prerequisite for the deferred T-0169 market-data **`35=BW` REPLAY carrier** (which is
the FIX 5.0 application-sequencing recovery message).

Two facts shape the decision:

1. **The F-038 market-data plugin SPI already models per-dialect FIX versions.**
   `PluginManifest` carries `beginString` (`FIX.4.2` / `FIX.4.4` / `FIXT.1.1`) and
   `applVerId` ("required iff `beginString=FIXT.1.1`"), each plugin supplies its own
   `dictionarySource()`, owns its outbound body encoders (raw bytes), and has a
   per-session **framing hook** explicitly intended to handle "FIXT.1.1 framing differs
   from FIX.4.4 framing" (F-038 design §4.5). `SessionDialectResolver.resolveAtLogon`
   already implements the negotiation checks (DIA-4 BeginString match; DIA-5
   ApplVerID-required-and-match for FIXT.1.1) and is wired on the market-data path.

2. **Artio 0.177 supports FIXT.1.1 natively.** The `artio-session-fixt-codecs` artifact
   ships `uk.co.real_logic.artio.fixt.FixDictionaryImpl`, the FIXT session-message
   codecs (`fixt.builder.LogonEncoder` with `DefaultApplVerID`, `Reject`, `Logout`,
   `ResendRequest`, `SequenceReset`), `fixt.ApplVerID`, and `fixt.SessionRejectReason`.
   `EngineConfiguration.overrideAcceptorFixDictionary(Class<? extends FixDictionary>)`
   registers a dictionary keyed by its `beginString`, so one engine can accept **both**
   `FIX.4.4` and `FIXT.1.1` logons and route each by BeginString;
   `SessionConfiguration.Builder.fixDictionary(...)` selects the dictionary on the
   initiator (client) side. The codebase simply does not depend on that jar yet.

## Decision

**Add FIXT.1.1 + FIX-application-version support as a market-data *dialect plugin*,
not as a new codec pipeline or a second order-entry acceptor.** Concretely:

1. **Application layer = a dialect plugin.** A `fix.5.0sp2.standard` `MdFixFormatPlugin`
   declares `beginString = "FIXT.1.1"`, `applVerId = "9"` (FIX.5.0SP2), supplies its
   dialect `dictionarySource()`, and emits FIX-5.0-SP2 application bytes — exactly as the
   in-tree `fix.4.4.standard` plugin already produces FIX 4.4 bytes. **No Artio FIX 5.0
   application-codec generation is required**: the MD outbound path hands
   `Session.trySend` fully-framed bytes and reads inbound `35=V` with a generic OTF
   tag-walk, so the application schema is plugin-owned, not Artio-codec-bound. This is the
   existing F-038 overlay-on-base model.

1a. **Separate, independently-versionable plugins that share implementation.** FIX 4.4
   and FIX 5.0 SP2 are **distinct plugin classes** (`Fix44StandardPlugin`,
   `Fix50Sp2StandardPlugin`), each with its own `(formatId, schemaVersion)`, so either
   can be upgraded or fixed without touching the other. The common standard-MD
   body-encoding (the `35=W`/`35=X`/`35=f`/`35=h` tag emission, which is version-stable —
   ApplVerID rides in the *header* via framing, not the body) is factored into a **shared
   base** (`AbstractStandardMdFormatPlugin`) that both extend; neither plugin composes the
   other's *instance* (which would couple their identity/lifecycle). The `35=BW`/`35=BX`
   application-sequencing messages of T-0169 are added to the FIX 5.0 plugin only.

1b. **Configurable set of enabled formats (boot-time).** The venue does **not** always
   run every format on the classpath. Which formats are active is boot-configurable via
   `market.md-fix.plugins.<formatId>.enabled` (default `true` for back-compat), so an
   operator can run FIX 4.4 only, FIX 5.0 SP2 only, or both. The registry activates only
   enabled formats; the dialect resolver rejects a Logon whose SenderCompID maps to a
   disabled/unknown format (DIA-2/DIA-3). This is *boot-time selection*, distinct from the
   F-038 non-goal of *runtime* enable/disable + hot-reload (still out of scope).

2. **Session/transport layer = Artio's FIXT codecs.** Depend on
   `artio-session-fixt-codecs`; register the FIXT `FixDictionaryImpl` on the
   market-data acceptor engine via `overrideAcceptorFixDictionary(...)` alongside the
   existing FIX 4.4 dictionary. Artio owns the FIXT session layer (Logon negotiation,
   `BeginString` on every message, Heartbeat / TestRequest / ResendRequest / Logout,
   sequence management). The plugin never touches the session layer.

3. **Negotiation = the existing resolver, gated by the feature flag.** Wire
   `SessionDialectResolver.resolveAtLogon` to validate `BeginString=FIXT.1.1` +
   `DefaultApplVerID (1137)` against the bound plugin's manifest (DIA-4 / DIA-5), and
   reject an unsupported per-message `ApplVerID (1128)` with `SessionRejectReason=18`
   (F-038 Rule DIC-4). Gate the whole path behind `SessionLayerFeature.FIXT_1_1`
   (promote it from `Unimplemented` once landed).

4. **Scope = market-data.** FIXT.1.1 lands on the **market-data** acceptor, where the
   plugin SPI, the dialect resolver wiring, and the `35=BW` REPLAY carrier all live.
   **Order-entry FIXT.1.1 is explicitly out of scope here** — order entry uses Artio's
   *generated* FIX 4.4 application codecs (`artiogen`), so a FIXT/FIX5 order-entry path
   would need real codec generation and is a separate, larger task to open if/when a
   venue requires FIX 5.0 *order entry* (not just market data).

## Rationale

- **Reuses the architecture the design already anticipated.** F-038 was built so that
  "future FIX 4.2 and FIXT.1.1 / FIX 5.0 plugins" are just plugins with their own
  `beginString`/`applVerId`/dictionary. Treating FIXT.1.1 as a dialect plugin is the
  intended extension point, not a new mechanism.
- **Removes the biggest cost driver.** The feared FIX 5.0 application-codec pipeline is
  unnecessary on the MD path because MD bodies are plugin-emitted raw bytes. What remains
  is Artio session-layer config (a dependency + a dictionary registration) plus wiring
  the already-written negotiation logic — a tractable, well-bounded change.
- **Keeps order entry on its proven FIX 4.4 codecs.** Most "FIXT.1.1" venue requirements
  are about the market-data and session layer; scoping OE out avoids a speculative codec
  build with no current driver.
- **Artio-native session layer** means we inherit correct FIXT Logon/sequence handling
  rather than hand-rolling it.

## Consequences

- New runtime dependency: `artio-session-fixt-codecs` (and its `FixDictionaryImpl` on the
  classpath); the MD acceptor engine registers both FIX 4.4 and FIXT.1.1 dictionaries.
- `SessionConfiguration` on the **test clients** must allow selecting the FIXT dictionary
  (`fixDictionary(...)`) so a system test can drive a `BeginString=FIXT.1.1` logon —
  today both Artio test clients default to `FIX.4.4` with no override.
- A FIX 5.0 SP2 MD dialect plugin (and its dictionary fragment) must be authored to
  exercise the path end-to-end and to land the T-0169 `35=BW` carrier.
- The reference FIX 4.4 plugin is refactored so its body-encoding moves to a shared
  `AbstractStandardMdFormatPlugin` base; `Fix44StandardPlugin` keeps its public
  `FORMAT_ID`/identity and the FIX 5.0 plugin reuses the base. Independent
  `(formatId, schemaVersion)` per plugin.
- New boot config `market.md-fix.plugins.<formatId>.enabled` (default `true`); the
  registry filters discovered plugins to the enabled set. Enabling a format you don't run
  is harmless; disabling the one a session maps to yields a DIA-2/DIA-3 Logon reject.
- `SessionLayerFeature.FIXT_1_1` flips from `Unimplemented("T-0034")` to implemented once
  the MD path negotiates FIXT.1.1.
- Order-entry FIXT.1.1 / FIX 5.0 order entry remains unaddressed by design — a future
  task if a venue needs it (would require Artio app-codec generation for FIX 5.0).

## Implementation pointers

- Dependency + dictionary: `pom.xml` (`artio.version` 0.177), `MdArtioLibraryConfiguration`
  (the MD `FixEngine`/`FixLibrary` beans) → `overrideAcceptorFixDictionary(uk.co.real_logic.artio.fixt.FixDictionaryImpl.class)`.
- Negotiation: `market-session` `SessionDialectResolver.resolveAtLogon` (DIA-4 / DIA-5
  already implemented) wired into the MD logon path; `SessionRejectReason=18` for DIC-4.
- Plugins: shared `AbstractStandardMdFormatPlugin` base (extracted from
  `Fix44StandardPlugin`'s body encoders); `Fix50Sp2StandardPlugin` (`formatId
  fix.5.0sp2.standard`, `beginString FIXT.1.1`, `applVerId 9`) on top of it. Separate
  `META-INF/services` entries.
- Format enablement: `market.md-fix.plugins.<formatId>.enabled` (default `true`) consumed
  by `MdFixConfiguration.discoverPlugins()` / `MdFixPluginRegistry`.
- Framing: make `MdArtioFixFramer` dialect-aware (BeginString + `1128` from the bound
  plugin's manifest, carried on `SubscriberSnapshot` as pre-encoded bytes).
- Feature gate: `SessionLayerFeature.FIXT_1_1` (`market-api`).
- Tests: extend the Artio test clients with a `beginString`/`fixDictionary` option; a
  system test driving a FIXT.1.1 logon + an application message.

## Related

- ADR-032 (Artio migration), ADR-029/030/031 (FIX MD plugin SPI / overlay model),
  ADR-024 (the FIX-engine decision).
- F-038 requirements DIA-4 / DIA-5 / DIC-4 (BeginString / ApplVerID negotiation rules).
- T-0169 (the `35=BW` REPLAY carrier this unblocks); T-0170…T-0173 (the split-out
  session-hardening siblings).
