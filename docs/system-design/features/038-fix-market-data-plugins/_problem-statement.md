# Feature 038 — FIX Market Data Plugins: Problem Statement

> **Status:** Pre-design. This document seeds the design phase; it does not prescribe a solution.
> The design phase produces `requirements.md` + `design.md` + one or more ADRs from this seed.

---

## Why this matters

The current FIX MD path (Feature 026, `MarketDataFIXAcceptor`) supports only FIX 4.4. Three forces motivate widening that:

1. **Counterparty diversity.** A meaningful fraction of institutional buy-side and HFT systems remain on FIX 4.2 — particularly legacy OMS/EMS deployments and proprietary algo platforms that pinned their dialect a decade ago and have not re-tested upgrades. Onboarding them today requires custom adapters outside the platform.
2. **Forward compatibility.** Newer mandates and some APAC venues prefer FIX 5.0 SP2 with FIXT.1.1 session separation. Without 5.0 support the platform cannot participate in those flows.
3. **Per-counterparty customization.** Even within one FIX version, counterparties routinely require custom tags (user-defined 5000+ range), proprietary repeating groups, vendor-specific message types, and dialect quirks (a non-standard symbol field, an extra timestamp granularity, a reserved tag for client order tracking). Today every such variation forces a fork or branch in `MarketDataFIXAcceptor`.

Today, supporting any of the above means editing `MarketDataFIXAcceptor` directly — a path that does not scale past a handful of versions/dialects and risks regressing existing FIX 4.4 behaviour each time.

The proposed direction is a **plugin architecture analogous to F-037's SBE plugin model**: each `(FIX version, dialect)` pair becomes a plugin implementing a stable SPI. The shape must differ from SBE because FIX MD is per-session, request-response, and session-stateful — properties SBE multicast does not share. The design phase must work out how much of F-037's SPI shape is reusable and what is FIX-specific.

## Constraints inherited from the platform

- **Allocation-free matching hot path.** Whatever the plugin SPI looks like, the matching-thread invocation path must remain allocation-free (Rule PLG-5 from F-037). Per-subscriber encoding may allocate; per-event dispatch must not.
- **One source of truth for depth.** `DepthCacheStore` + `DepthCacheEntry` are the single authoritative book-state holder for MD purposes; per-instrument matching seqNum (`RptSeq`) comes from `DepthCacheEntry.lastSequenceNumber()`. All FIX plugins must read from this source so subscribers see a consistent seqNum stream across plugins and across the SBE feed.
- **FIX session layer is shared.** Feature 005's session machinery (logon, heartbeat, gap-fill, persistence) is shared across FIX 4.4 admin, order entry, and MD today. Plugins should not duplicate session machinery; they should hook into the existing one.
- **No regression of Feature 026 behaviour.** Existing FIX 4.4 MD subscribers must see byte-identical (or behaviourally-identical) output after migration to the plugin model.

## Decisions the design phase must resolve

Each decision below cascades into others; the design phase must reach a defensible answer for all, with rationale. The numbering is for reference, not priority.

### D1. Plugin scope boundary

Where does the plugin's surface end and the platform's begin?

- **(a) Translation-only.** Plugin = `BookChanged` → FIX wire bytes for one `(version, dialect)`. Platform owns the QFJ acceptor, session state, subscription registry, dispatch loop.
- **(b) Full endpoint.** Plugin = own port, own QFJ `Initiator`/`Acceptor`, own sessions, own subscription state, own encoder. Platform only feeds it matching events.
- **(c) Hybrid.** Plugin owns message construction + dialect-specific subscription semantics; platform owns session machinery and a thin coordination layer.

**Why this is the most important decision:** it determines whether subscription state, session machinery, and QFJ config are shared or duplicated across versions. Every other decision is conditional on it.

### D2. Custom-extension model

Counterparty extensions overwhelmingly extend a base FIX version rather than replacing it. The design must specify how:

- **Full-plugin-per-extension.** Each counterparty extension is its own plugin. Simple but heavy — encoder logic duplicated, dictionary duplicated.
- **Decorator / overlay.** A base plugin (e.g., `fix.4.4.standard`) exposes hookpoints (`addCustomTagsToSnapshot`, `appendCustomGroup`, ...); extensions register against the base. One encoder body, N overlays.
- **Message-type registry.** Extensions register handlers per message type; base plugin invokes the chain. More invasive structurally but lets extensions own entire message types.

### D3. Plugin identity surface

SBE chose `(formatId, schemaVersion)`. For FIX, candidates:

- `(beginString, dialect)` — e.g., `("FIX.4.4", "standard")`, `("FIX.4.4", "acme-2025")`, `("FIXT.1.1", "standard")`.
- `(fixVersion, dialect)` with a `beginString` derived field.
- `(formatId)` where `formatId` is a single dotted string like `"fix.4.4.acme-2025"`.

The identity surface also implies a **dialect-resolution mechanism**: how does the platform decide which plugin a given session should route to? Options: explicit per-session config, BeginString + Logon.HeartBtInt heuristic, Logon.RawData token, an out-of-band registry.

### D4. Subscription-state ownership

Per-session subscription state today (in F-026) is held inside `MarketDataFIXAcceptor`. With multiple plugins:

- **Centralized.** One subscription registry the platform owns; plugins consult it. Easier for cross-plugin features (kill switch, halt broadcast, admin queries).
- **Plugin-local.** Each plugin tracks its own subscribers. Necessary if dialects differ enough in subscription semantics (MDReqGrp tag set, depth conventions, frequency negotiation) that a shared schema is awkward.

Likely outcome is a hybrid: a thin shared registry of `(session, instrumentId)` membership plus plugin-local extension state. Design must spell that out.

### D5. Relationship to the F-037 SBE plugin SPI

- **(a) Unified `MdSbeFormatPlugin` SPI.** One interface that both SBE and FIX plugins implement, with the `MdSbeChannelBinding` abstraction generalized enough to cover Aeron multicast groups, FIX sessions, and TCP-per-subscriber.
- **(b) Two parallel SPIs.** `SbeFormatPlugin` (today) and `FixFormatPlugin` (new). They share only the upstream data path (`BookChanged`, `DepthCacheStore`).

The conversation that produced this document compared the two paths (broadcast vs per-session; stateless vs session-stateful; once-encode vs per-subscriber-encode; separate control plane vs control-plane-is-the-session). The shape mismatch is real; (b) is honest about it but doubles the SPI surface. The design must pick one and justify.

### D6. Migration path for Feature 026

`MarketDataFIXAcceptor` is in production today.

- **(a) Strangler fig.** Extract its encoder into `fix.4.4.standard` plugin, route existing 4.4 sessions through the new plugin transparently. F-026 itself is gradually replaced module-by-module.
- **(b) Parallel deployment.** Keep F-026 running for 4.4; build the plugin system alongside; new versions (4.2, 5.0) only available through the plugin system. Once 4.4 plugin reaches feature parity, retire F-026.

(a) is cleaner long-term but riskier short-term (every commit risks regressing 4.4). (b) is safer but leaves two code paths to maintain for an indeterminate window.

### D7. QFJ data-dictionary handling

Each FIX version requires its own `DataDictionary` XML. Custom extensions require merged/overlaid dictionaries.

- Who owns the XML? Plugin ships its own dictionary file in its jar?
- When is dictionary validation performed? Boot (catches typos early but slows startup), session-establishment (catches per-session config errors), or per-message (most precise but per-message cost)?
- How are overlaid dictionaries built? At boot from a base + extension manifest? Or at runtime?

### D8. Snapshot data source — confirm reuse

F-037's `DepthCacheStore` + `DepthCacheSnapshotProvider` (T-0104) — same source should serve FIX MD plugins. Each FIX plugin reads the same depth state and encodes it differently. Design must confirm:

- The seq-lock retry semantics on `DepthCacheEntry` (T-0104) are safe for the per-session-encode pattern (potentially many concurrent readers from many FIX session threads).
- Each FIX session thread should hold its own `DepthCacheSnapshotProvider` instance (per the T-0104 contract that flyweight reuse is not thread-safe).

### D9. Performance / hot-path constraints

FIX inherently re-encodes per session (each session has its own sequence numbers and sender/target comp IDs in the header). Cost grows linearly with subscriber count.

- **Re-encode per session.** Simplest; cost is O(N).
- **Encode body once + stamp per-session header.** Cuts cost ~60–80% at high N (header is small compared to a 10-level snapshot body). Requires plugin discipline about what's session-specific vs session-agnostic.
- **Cache encoded bytes when underlying state has not changed.** Helps for periodic snapshot refresh paths where many sessions get the same content. Adds invalidation complexity.

Decision should be informed by realistic subscriber counts (current production: tens; potential future: low hundreds).

### D10. Test infrastructure

- Each plugin needs a QFJ-based IT (template: `MarketDataFIXAcceptorIT`).
- Extension overlays need an overlay-aware test pattern — verify base behaviour is preserved and overlay tags appear in the right place.
- A reference test-dialect plugin (analog to F-037's planned test plugin) validates the SPI boundary from a third-party perspective without exposing real internals.

## Out of scope for the design phase

- **FIX order-entry SPI redesign.** This work is MD-only. Order entry stays where it is.
- **Replacement of the FIX session layer (Feature 005).** Sessions stay shared; plugins only own MD message construction.
- **Cross-venue MD aggregation.** Consuming external venues' FIX feeds is a separate problem.
- **MD feed bridging across FIX versions.** A 4.2 subscriber receives 4.2-encoded events; a 5.0 subscriber receives 5.0-encoded events. The design does not assume any wire-level translation between the two outputs.

## Deliverables of the design phase

- `requirements.md` — Rules (likely groups: FMP for plugin model, FXT for FIX transport/sessions, EXT for extension overlay, SUB for subscription state, DIA for dialect/dictionary, MIG for F-026 migration) + acceptance criteria across phases.
- `design.md` — Plugin SPI definition, dialect/extension model, dictionary loading, subscription-state architecture, migration plan from F-026, performance targets, test strategy, phasing.
- **ADRs:**
  - ADR — plugin-scope decision (D1).
  - ADR — SBE/FIX SPI relationship (D5).
  - ADR — F-026 migration approach (D6).

## Proposed phasing (for design-phase discussion)

These phases are proposed, not committed; the design phase may restructure them.

- **Phase 1 — SPI extraction.** Define the plugin SPI; extract `MarketDataFIXAcceptor`'s encoder as `fix.4.4.standard` plugin; route F-026 through the SPI internally. **Behaviour-preserving.** No new wire formats. Proves the abstraction works without changing what subscribers see.
- **Phase 2 — FIX 4.2 plugin.** Add the most-requested legacy version. Validates the SPI handles version-difference encoding correctly.
- **Phase 3 — FIX 5.0 / FIXT.1.1 plugin + extension overlay model.** Add 5.0 (separate session layer, ApplVerID) and ship the extension-overlay mechanism that D2 resolves.
- **Phase 4 — Reference custom-extension plugin + authoring guide.** Build a deliberately-trivial dialect plugin that demonstrates the extension surface, plus `docs/system-design/features/038-fix-market-data-plugins/third-party-plugin-guide.md`.

## Dependencies

- **Feature 026** (`MarketDataFIXAcceptor`) — directly affected. Migration plan must preserve current behaviour during cutover.
- **Feature 005** (FIX Session) — session layer is shared; D1 governs how plugins interact with sessions.
- **Feature 037** (SBE Market Data Feed) — the SPI prior art; D5 governs whether SPIs unify or stay parallel.
- **T-0104** (`DepthCacheSnapshotProvider`) — same snapshot source reused; D8 confirms thread-safety story for many-concurrent-readers.
- **F-014** (FIX Session HA) — once plugins own subscription state, the HA model must replicate that state on failover. Out of scope for this design but flagged for downstream impact.

## Open questions to surface in the design conversation

These are explicitly *open*; the design phase chooses answers.

- Does the platform need to support multiple plugins serving the same `(BeginString, dialect)` (e.g., for A/B-testing two encoder implementations against each other)? Probably no for v1, but worth pinning.
- Is there value in letting one FIX session subscribe to multiple plugins simultaneously (e.g., 4.4 MD plus 4.4-with-custom-extension on the same connection)? Likely no — one session, one plugin.
- How does kill switch / venue-halt broadcast interact with plugin-local subscription state? Likely: shared registry surfaces the membership view, plugins encode the halt notification in their respective dialects.
- Replay / persistence: F-026 currently does not persist MD output. Should plugins be free to do so per-dialect, or is non-persistence a Rule?

## Origin

2026-05-18 — surfaced as a successor topic to T-0099 (F-037 Phase 2) close-out. Before starting T-0100 (F-037 Phase 3), the project agreed FIX MD needed an analogous plugin treatment to handle multi-version + custom-dialect support. This document is the seed for the design phase that must precede any FIX-MD-plugin implementation work.

**Author of seed:** Claude (Opus 4.7), in conversation with the project owner.

## Related

- [Feature 026 — Incremental Market Data](../026-incremental-market-data/_index.md) — the existing FIX 4.4 MD subsystem that this feature plans to plug-ify and extend.
- [Feature 037 — SBE Market Data Feed](../037-sbe-market-data-feed/_index.md) — SPI prior art; the conversation that produced this seed compared the two distribution models in detail.
- [Feature 005 — FIX Session](../005-fix-session/_index.md) — shared session machinery the plugins depend on.
- T-0099 (Done): F-037 Phase 2 — completed immediately before this seed was drafted.
- T-0100 (Planned): F-037 Phase 3 — sequenced after this design phase per the project owner's direction.
