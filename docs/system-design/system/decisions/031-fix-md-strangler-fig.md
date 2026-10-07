# Decision 031 — F-026 → F-038 strangler-fig migration via body-encoder seam

## Decision

Feature 038's `fix.4.4.standard` plugin replaces Feature 026's body-encoder seam in a strangler-fig migration. The cut is **body-encoder-only**: F-026's `DeltaEncoder.encode` and `SnapshotEncoder.encode` become the implementation of the SPI's `encodeBody` family inside the `fix.4.4.standard` plugin. F-026's per-session FIX framing, pending-slot coalesce machinery, `IoThread` writer pool, MDReqID substitution, entitlement model, and `RptSeq` sourcing from `DepthCacheEntry.lastSequenceNumber()` (T-0104) remain untouched.

## Consequences

- The seam is small and verifiable: a single wire-diff IT against pre-strangler F-026 output suffices for parity (AC-4). Non-deterministic fields (`SendingTime`, `MsgSeqNum`, `BodyLength`, `CheckSum`, `SenderCompID`, `TargetCompID`) are enumerated in Rule MIG-2 and validated against generation-rule rather than byte-equality.
- During cutover, a feature flag (`market.md-fix.migration.f026-compat-default`) defaults unmapped 4.4 SenderCompIDs to the new plugin path. The flag is a one-shot migration affordance, removed after explicit dialect mappings exist for all 4.4 sessions.
- Rollback is viable as long as F-026's pre-strangler encoder classes (`DeltaEncoder`, `SnapshotEncoder`) remain in the build. The compat flag flipped to `false` reverts unmapped sessions to Logon-rejection (DIA-2 `INVALID_DIALECT_CONFIG`); explicit re-mappings can route them back to F-026 if needed.
- One piece of F-026 machinery is rewired without being replaced: the pending-slot coalesce path's `35=W` re-encode now invokes the bound plugin's `encodeSnapshotFullRefreshBody` via `SafePluginProxy` rather than calling `SnapshotEncoder.encode` directly. This is necessary because overlay plugins (e.g., `fix.4.4.acme-2025`) extend the snapshot with dialect-specific tags that a direct F-026 call would not produce. The coalesce slot itself remains per-(session, instrumentId, plugin) and lives in the plugin-local extension state (SUB-2).
- F-026's IT corpus remains valid at the wire-test level. Re-running it against the plugin path produces AC-4 evidence; new tests are not required for the strangler itself, only for new dialects (Phases 2+).

## Rationale

Two alternatives were considered:

- **Whole-encode-plus-frame replacement.** Replace both the body encoder and the per-session framer in one cut. Pro: cleaner end state. Con: every component touched by F-026 (slot coalesce, writer pool, MDReqID substitution) must be re-validated for parity in one step. Parity drift is much harder to localise.
- **Two-phase strangler.** Phase 1 replaces body encoder; phase 2 replaces framer later if needed. Pro: lower risk per phase. Con: extends the period during which two code paths cooperate; complicates AC-4 if framer cutover happens partway.

The body-encoder-only cut is the industry-standard strangler-fig pattern for FIX MD migrations (NYSE Pillar's migration, LSE Millennium's migration both followed this approach). The body encoder is a pure function — input matching event, output FIX body bytes — which makes wire-diff testing trivial. The framer, by contrast, touches per-session state (`MsgSeqNum`, `MDReqID` substitution, write-time clock) and is much harder to parity-test under load. Leaving the framer in F-026 keeps the well-tested per-session machinery alive and turns AC-4 into a tractable test.

The accepted trade-off is that some F-026 "untouched" machinery actually has one new edge to the plugin layer (the coalesce-path `35=W` re-encode). This is necessary for overlay correctness and is documented explicitly in F-038 design §7.2 so an implementer does not miss it.

## Implementation

- F-038 design §7 captures the strangler scope (§7.1: what the cut replaces; §7.2: what stays untouched, with the coalesce-rewire annotation; §7.3: parity verification; §7.4: rollback).
- F-038 requirements MIG-1 (strangler migration), MIG-2 (byte-identical or behaviourally-identical), MIG-3 (no session machinery changes), MIG-4 (compat-default flag).
- F-038 AC-4 (wire-diff parity IT against pre-strangler F-026).
- F-038 Phase 1 is exclusively this strangler cut; Phases 2–4 add new dialects and the overlay model on top.

## Amendment — T-0215 (2026-10-07): the parity rule is retired

The migration this decision describes is complete, and its parity rule (F-038 Rule MIG-2 / AC-4:
the `fix.4.4.standard` plugin's bytes equal Feature 026's pre-migration bytes) has done its job.
It is **superseded** for the body layout: T-0215 changed the layout on purpose, because the
pre-migration layout was not readable by a stock FIX 4.4 decoder (`Symbol` at message level on
`35=X`, no `MDUpdateAction` on trade prints, a non-standard `MDEntryType=f` row, `35=h` without
`TradingSessionID`). Carrying those bytes forward was a consequence of the strangler cut, not a
requirement of the venue.

What now holds instead:

- **The reference is the FIX 4.4 dictionary, not Feature 026's old output.** The plugin's output
  must decode, with validation on, by decoders generated from the unmodified FIX 4.4 dictionary
  (`Fix44MarketDataStockDecoderConformanceTest`, and over the wire
  `MarketDataStockDecoderSystemTest`).
- **Exact layouts are pinned by the plugin's own unit tests** (`Fix44StandardPluginTest`), which
  replace the wire-diff corpus as the regression guard.
- **`RptSeq (83)` at message level is the one documented extension** (api-contracts.md, "Market
  Data Message Layouts"). It is kept because gap detection and replay depend on it.
- The rest of this decision is unchanged: the framer, the pending-slot coalesce machinery, the
  writer pool and `MDReqID` substitution stay platform-owned.

## Related

- Decision 029 — FIX MD plugin SPI is translation-only.
- Decision 030 — Two parallel MD plugin SPIs (SBE and FIX).
- Feature 026 — Incremental Market Data (the path being plug-ified).
- Feature 038 — FIX Market Data Plugins (the new SPI).
- T-0104 — `DepthCacheSnapshotProvider` (shared snapshot source for all MD plugins).
