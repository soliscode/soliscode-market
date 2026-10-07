# ADR 035 — Strict FIX 5.0 SP2 market-data conformance

**Status:** Accepted (2026-06-11) — design; implementation tracked in T-0177.

## Context

ADR-034 / T-0034 landed FIXT.1.1 negotiation and the `fix.5.0sp2.standard`
market-data dialect plugin; T-0169 / T-0175 added REPLAY recovery, with T-0175
wiring the FIX 5.0 `35=BW` carrier using a **pragmatic venue dialect** (the
instrument as `Symbol(55)`, the range as `ApplBegSeqNum(1182)`/`ApplEndSeqNum
(1183)`, mirroring the FIX 4.x `35=V` overload). The constitution now states a
goal that the session-layer and market-data FIX implementations be a *reference
implementation* — correct and spec-conformant, not a minimal just-works dialect.
This ADR records the decisions that close the gap between the pragmatic FIX 5.0
SP2 MD profile and strict FIX 5.0 SP2 conformance (T-0177).

## Decision

### 1. Application-stream identity: `ApplID` / `RefApplID` = the instrument `Symbol`

FIX 5.0 SP2 application sequencing identifies an application message stream by
`ApplID (1180)` (and `RefApplID (1355)` when referencing one). The venue's MD
feed is per-instrument, so **the application-stream id is the instrument
`Symbol`**. Inbound `35=BW` carries `RefApplID(1355) = Symbol` inside the
`NoApplIDs(1351)` group; the venue resolves it to an `instrumentId` exactly as it
resolved `Symbol(55)` before. No numeric/opaque stream-id indirection is
introduced — the symbol *is* the stream key, which keeps the mapping transparent
and matches how subscribers already address instruments.

### 2. Spec-accurate `35=BW` / `35=BX` / `35=BY` application sequencing

- **`35=BW` ApplicationMessageRequest** (inbound): `ApplReqID(1346)`,
  `ApplReqType(1347)=0` (retransmission of indexed application messages), and a
  `NoApplIDs(1351)=1` group of `{ RefApplID(1355)=Symbol, ApplBegSeqNum(1182),
  ApplEndSeqNum(1183) }`. Decoded by the OTF acceptor (`RefApplID` replaces the
  T-0175 top-level `Symbol`), routed through the unchanged carrier-agnostic
  `onReplayRequestArtio`.
- **`35=BX` ApplicationMessageRequestAck** (outbound): echoes `ApplReqID(1346)`,
  `ApplReqType(1347)=0`, `ApplResponseType(1348)` (`0` proceeding / `2` no-data),
  and the `NoApplIDs` group echoing `RefApplID` + range. Sent before the
  retransmitted `35=X` (poll thread) so its `MsgSeqNum` precedes them.
- **`35=BY` ApplicationMessageReport** (outbound, on completion): `ApplReportID
  (1356)`, `ApplReportType(1426)=3` (ApplLastSeqNum), and `NoApplIDs` of `{
  RefApplID(1355)=Symbol, ApplLastSeqNum(1357)=last replayed RptSeq }`. Emitted
  on the MD dispatch thread **after** the last retransmitted `35=X`, via the
  frame-slot pipeline (`FrameSlot.MSG_TYPE_APPL_MSG_REPORT`), so its `MsgSeqNum`
  follows the `35=X` monotonically. Only for FIXT.1.1 / FIX 5.0 SP2 subscribers
  and only when a real retransmission occurred (`replayed > 0`); the aged-out
  fallback re-streams a fresh `35=W` and gets no `35=BY`.

The `35=BW`/`35=BX`/`35=BY` bodies are owned by `Fix50Sp2StandardPlugin`
(`static` encoders) per ADR-034 §1a — 5.0-only messages live on the 5.0 plugin,
not the shared FIX 4.4 base; the dialect-agnostic dispatcher only frames + sends
the pre-encoded body.

### 3. `35=W`/`35=X` body fields: conformant as-is; optional 5.0 enrichments deferred

The **mandatory** field set for `MarketDataSnapshotFullRefresh (35=W)` and
`MarketDataIncrementalRefresh (35=X)` is identical between FIX 4.4 and FIX 5.0
SP2 (the `NoMDEntries` group + the `Instrument` block satisfied by `Symbol`), so
the bytes the shared `AbstractStandardMdFormatPlugin` emits are **already
conformant FIX 5.0 SP2** when framed `8=FIXT.1.1` + `1128=9`. FIX 5.0 SP2's
*optional* MD enrichments — `MDFeedType(1022)`, `SecurityID(48)`/
`SecurityIDSource(22)`, `Parties` — require data the venue's domain model does
not carry (instruments are symbol-only; a single aggregated depth feed). Emitting
them empty/placeholder would be **less** conformant, not more, so they are
deliberately **not** emitted. If a venue's domain model gains security
identifiers or multiple feeds, a follow-up adds them as a 5.0-specific override
of the shared base (independently versionable per ADR-034 §1a).

### 4. Broader FIX 5.0 SP2 MD messages: deferred (no driver)

FIX 5.0 SP2 defines MD messages beyond the depth/status/sequencing subset
(e.g. `MarketDataRequest (35=V)` is shared; `SecurityDefinition`/
`SecurityList`, `MarketDataStatisticsRequest/Report`). None has a current venue
driver and they are **deferred** — opened as a task if/when a venue requires
them. The shipped `FIX50SP2.xml` covers the messages the plugin actually
emits/decodes (a focused fragment, not the full SP2 catalogue).

### 5. Populated dictionary

`Fix50Sp2StandardPlugin` ships a real `FIX50SP2.xml` (header/trailer + the MD and
application-sequencing messages/fields it uses), replacing the minimal stub. On
the MD path it stays informational (inbound OTF tag-walk, outbound plugin-emitted
bytes, `messageValidationStrategy=none()`), but it is no longer a stub and gives
third-party tooling a real schema for the venue's 5.0 SP2 MD dialect.

## Consequences

- The `35=BW` carrier is now strict FIX 5.0 SP2 (NoApplIDs/RefApplID), not the
  T-0175 venue overload; the FIXT.1.1 test client sends the spec-accurate form.
- A `35=BY` completes every successful FIXT.1.1 retransmission, giving clients an
  explicit ApplLastSeqNum checkpoint — emitted seqnum-safe via the frame
  pipeline.
- `MdFixAcceptorBridge` / `MdFixEventDispatcher` reference `Fix50Sp2StandardPlugin`
  for the `35=BY` body (within `market-marketdata`); the dispatcher stays
  format-agnostic (it frames a pre-encoded body).
- The depth bodies are unchanged (already conformant); no FIX 4.4 regression.
- Optional 5.0 MD enrichments and broader 5.0 MD messages remain deferred,
  documented here rather than left as silent gaps.

## Amendment — T-0215 (2026-10-07): §3 corrected

§3 said the `35=W` / `35=X` bodies were "already conformant FIX 5.0 SP2" as emitted. That was
wrong when written, and is now true except for one field. Checked against the FIX 4.4 and
FIX 5.0 SP2 reference dictionaries (the QuickFIX `FIX44.xml` / `FIX50SP2.xml`):

- In **both** versions `35=X` has no `Instrument` block at message level: the instrument belongs
  inside each `NoMDEntries` entry, and `MDUpdateAction (279)` is required as the first field of
  every entry. The bodies §3 described put `Symbol` at message level and left `279` off trade
  prints. T-0215 fixed both, in the shared base, so both dialects are corrected together.
- `MDEntryType (269)` has no value `f` in either version. The status row the base could add to a
  snapshot is removed. Status is a `35=f` message.
- `TradingSessionID (336)` is required on `35=h` in both versions. It is now sent.
- **`RptSeq (83)`**: FIX 4.4 does not define it on `35=W` / `35=X` at all. FIX 5.0 SP2 does, but
  **inside each `NoMDEntries` entry**, not at message level where the venue writes it. The
  message-level `83` is therefore the venue's one documented extension in both dialects. Moving
  it into the entries for the 5.0 SP2 dialect would make that dialect strictly conformant, at
  the cost of the two dialects no longer sharing a body. Not done here, no driver yet.

Not verified, recorded so it is not mistaken for settled: the QuickFIX FIX 5.0 SP2 dictionary
marks `LastUpdateTime (779)` as required on `35=W`. Whether the published FIX 5.0 SP2
specification requires it has not been checked against the specification itself, and the venue
does not send it.

The shipped `FIX50SP2.xml` fragment was brought in line with the emitted layout.

## Related

- ADR-034 (FIXT.1.1 / FIX 5.0 SP2 MD dialect plugin), ADR-029/030/031 (FIX MD
  plugin SPI / overlay model).
- T-0034 (FIXT.1.1), T-0169 / T-0175 (REPLAY + the `35=V` and pragmatic `35=BW`
  carriers), T-0177 (this work).
- constitution.md §1 (reference-implementation goal).
