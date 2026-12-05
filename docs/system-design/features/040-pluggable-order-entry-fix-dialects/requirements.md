# Feature 040 — Pluggable Order-Entry FIX Dialects: Requirements

> See [design.md](design.md) for the design decisions and approach.
> Architectural decision recorded in [ADR-036](../../system/decisions/036-order-entry-fix-dialect-spi.md).

---

This feature delivers the **order-entry / session-layer** analogue of the F-038
market-data FIX plugin architecture. Each `(FIX version, dialect)` pair the venue
accepts for **order entry** — standard FIX 4.2, standard FIX 4.4, FIXT.1.1 / FIX
5.0 SP2, and future per-counterparty extensions — is expressed as a plugin loaded
at venue boot via `ServiceLoader` and addressed by a dotted `formatId` (e.g.
`fix.4.4.oe.standard`, `fix.5.0sp2.oe.standard`, `fix.4.2.oe.standard`). Unlike
the outbound-only MD SPI, the order-entry SPI is **bidirectional**: it decodes
inbound application messages (`35=D/F/G/q`) and encodes outbound application
messages (`35=8/9/j`). The reference FIX 4.4 plugin is the strangler-fig
replacement for the current `ArtioFixTranslator` / `ArtioExecutionReportBuilder`
path and must be wire-parity-identical for existing 4.4 sessions. The session
machinery (Artio session protocol, `OrderContextStore`, `PreTradeValidator`,
matching dispatch) is shared and **dialect-agnostic** — plugins own translation
only.

## Rules

Rules are grouped by responsibility area. Each rule prescribes one observable
behaviour and is referenced by the acceptance criteria below.

### Order-Entry Plugin SPI (OEP)

#### Rule OEP-1 — Single SPI for all order-entry FIX formats
Every order-entry FIX wire format the venue accepts — including the in-tree
reference FIX 4.4 plugin — MUST implement the same order-entry FIX plugin SPI.
There is no privileged "built-in" FIX 4.4 order-entry path that bypasses the SPI.
(Mirrors F-038 Rule FMP-1.)

#### Rule OEP-2 — Plugin discovery via Java `ServiceLoader`
Order-entry plugins MUST be discovered at venue boot via Java `ServiceLoader`,
including the in-tree reference plugins (their `META-INF/services` descriptors
ship in their jars). (Mirrors FMP-2.)

#### Rule OEP-3 — Plugins declare immutable identity
Each plugin MUST expose an immutable `OePluginManifest` — `formatId`,
`schemaVersion`, `beginString`, optional `applVerId` (required iff
`beginString = FIXT.1.1`), optional `extendsBase`, `maxBodyBytes` — cached at
boot and never recomputed. `(formatId, schemaVersion)` MUST be unique across
loaded plugins. (Mirrors FMP-3.) *As built (T-0180):* `formatId` alone must be unique:
a session binds to a dialect by format id, so two schema versions of one format cannot
both be loaded, and the registry fails boot on either.

#### Rule OEP-4 — One order-entry acceptor serves all dialects
A single Artio order-entry acceptor MUST serve every loaded dialect; dialect
selection is per-session, resolved at Logon. There is no per-dialect acceptor.
(Mirrors FMP-4.)

#### Rule OEP-5 — Translation-only scope
A plugin owns dialect-specific **translation only**: inbound tag-walk + wire-value
mapping, and outbound body encoding. The platform owns the FIX session protocol,
`MatchingCommand` construction, `PreTradeValidator`, `OrderContextStore`, message
framing, and matching dispatch. A plugin MUST NOT build `MatchingCommand`s, touch
the order-context store, or run pre-trade checks. (Mirrors FMP / ADR-029.)

### Inbound Decode (DEC)

#### Rule DEC-1 — Raw OTF decode to a dialect-agnostic view
A plugin MUST decode inbound application messages by an OTF tag-walk (no generated
per-dialect Artio application decoder) into a reusable, dialect-agnostic flyweight
view (`OeNewOrderView` / `OeCancelView` / `OeCancelReplaceView` /
`OeMassCancelView`).

#### Rule DEC-2 — Plugin owns tag numbers and wire-value mappings
A plugin MUST own its dialect's FIX tag numbers and the mapping of wire values to
domain enums (`Side`, `OrderType`, `TimeInForce`, `PegType`, …). No FIX tag
number or wire-value constant for an application field may live in the
platform/session code.

#### Rule DEC-3 — Platform owns command construction and validation
The decoded view MUST be turned into a `MatchingCommand`, validated by
`PreTradeValidator`, checked against `OrderContextStore`, and dispatched by the
**platform**, with no dialect awareness. These components are unchanged.

#### Rule DEC-4 — Clean reject for unsupported inbound
An inbound message type or field the bound dialect does not support MUST be
rejected cleanly (Business Message Reject / session reject with `Text(58)`), never
silently mis-decoded or dropped.

### Outbound Encode (ENC)

#### Rule ENC-1 — Plugin emits raw application body bytes
A plugin MUST encode outbound application messages (`ExecutionReport 35=8`,
`OrderCancelReject 35=9`, `BusinessMessageReject 35=j`) as raw body bytes into a
caller-supplied buffer; it MUST NOT own the FIX session header/trailer or
seq-num.

#### Rule ENC-2 — Platform frames and sends
The platform MUST frame the plugin body (`8=<beginString>` … `35=<type>` header +
body + `10=` trailer) and send via `Session.trySend(…, seqNum, msgType)`; Artio's
session layer retains seq-num allocation and ResendRequest replay.

#### Rule ENC-3 — Allocation-free encode
Outbound encoding MUST be allocation-free (reusable buffers); inbound decode views
MUST be reusable flyweights. The hot path stays heap-allocation-free per message.
Encoding runs on several threads, possibly at once: it MUST be thread-safe, and any
buffer or state it reuses MUST be one per thread.

### Negotiation (NEG)

#### Rule NEG-1 — Reuse `SessionDialectResolver`
Order-entry Logon dialect resolution MUST reuse `SessionDialectResolver.resolveAtLogon`
(DIA-2..5): explicit/`default` `SenderCompID → formatId` mapping, `BeginString`
match (DIA-4), and `DefaultApplVerID(1137)` match for FIXT.1.1 (DIA-5).

#### Rule NEG-2 — Compose, don't replace, password auth
The order-entry Logon `AuthenticationStrategy` MUST compose the existing password
`OrderEntryAuthenticationStrategy` with dialect resolution; a password failure or
a dialect mismatch each reject the Logon (`Logout(35=5)` with `Text(58)`). *As built
(T-0181):* by the user's decision a credential failure (a wrong password, a lockout, a
CompID configured for FIXP) is refused as before, by closing the connection with no
`Logout`; only a dialect mismatch is answered with a `Logout` and its `Text(58)`.

#### Rule NEG-3 — Per-session codec binding
The resolved `formatId` MUST be bound to the session at Logon; the acceptor MUST
select the bound plugin for every inbound decode and outbound encode on that
session. No global single-dialect translator/encoder remains on the hot path.

#### Rule NEG-4 — Per-message `ApplVerID` for FIXT sessions
For FIXT.1.1 sessions, a per-message `ApplVerID(1128)` override that is
unsupported MUST be rejected with `SessionRejectReason=18` (DIC-4), reusing the MD
validator pattern.

#### Rule NEG-5 — Opt-in via `SessionLayerFeature`
Order-entry dialect negotiation MUST be gated by a `SessionLayerFeature` flag
(reuse/extend `FIXT_1_1`); with the feature off, behaviour is exactly today's FIX
4.4-only path. *As built (T-0181):* by the user's decision the flag is a new value,
`OE_DIALECT_NEGOTIATION`, so that a venue negotiating FIXT.1.1 for market data does not
start negotiating order-entry dialects too. Also by the user's decision it is read once,
at start-up: a reload that changes it takes effect at the next start.

#### Rule NEG-6 — No hardcoded `BeginString` literal
The composite session key and any other BeginString use on the order-entry path
MUST be composed from `manifest.beginString()`; the literal `"FIX.4.4"` MUST NOT
appear on the order-entry path. *As built (T-0181):* the key is composed from the
session's `BeginString`, which the dialect binding makes the bound manifest's
(design §6.1, "Session keys").

### Capabilities (CAP)

#### Rule CAP-1 — Dialects declare capabilities
Each plugin MUST declare its supported message types and optional features
(`OeCapabilities`) so the platform can route/reject by capability rather than by
trial decode.

#### Rule CAP-2 — Version deltas honoured
A dialect MUST honour its version's wire model (e.g. FIX 4.2 `ExecTransType(20)`
exec-report model and absence of `OrderMassCancelRequest(35=q)`; FIX 5.0 SP2
TIF/enum extensions), not the FIX 4.4 model by default.

#### Rule CAP-3 — Throttle extension (FIX 5.0 SP2)
A dialect MAY declare the FIX throttle extension (`OeCapabilities`), and
`fix.5.0sp2.oe.standard` MUST. A dialect that declares it decodes `ThrottleInst`
(1685) on `NewOrderSingle` and `OrderCancelReplaceRequest` and decodes
`UserRequest` (35=BE); and encodes `UserNotification` (35=CB) and `UserResponse`
(35=BF) with `ThrottleParamsGrp`, `ThrottleResponse` on `ExecutionReport`, and
`BusinessMessageReject` with `BusinessRejectReason` 8, 9 and 10 for every
order-entry message type. The types crossing the SPI for it live in `market-api`
`fixoe.spi`. Required by Feature 027 Rules TX-1 to TX-8
([027 requirements](../027-rate-limiting/requirements.md)); T-0182 built the types, with their decoding and encoding, and T-0376 their behaviour.

### Price Types (PT)

#### Rule PT-1 — What an order's price means
A FIX 4.4 or FIX 5.0 SP2 dialect MUST read `PriceType (423)` on `NewOrderSingle` and
`OrderCancelReplaceRequest` and pass it to the platform; the platform MUST either convert the
order's `Price (44)` and `StopPx (99)` from it to the instrument's own price, after the dialect's
refusals and T-0288's exactness check and before every other price or risk check, or refuse the request. No value is ignored. Supported: 1 (percentage) on an
instrument priced as a percentage of par, 2 (per unit) on one priced per unit, and 4 (discount) and
5 (premium) on a percentage-of-par instrument (100 − value, 100 + value). Every other value, and a
value that does not fit the instrument, is refused. Reports show the instrument's own price. Built by
T-0482; design §6.4.

### Quantity Types (QT)

#### Rule QT-1 — What an order's quantity counts
A FIX 4.4 or FIX 5.0 SP2 dialect MUST read `QtyType (854)` on `NewOrderSingle` and
`OrderCancelReplaceRequest` and pass it to the platform; the platform MUST take or refuse the request
by it, after the dialect's refusals and T-0288's exactness check, right after `PriceType (423)` (Rule PT-1),
and before every other quantity or risk check. No value is
ignored. Supported: 1 (contracts) on every instrument, and 0 (units) where the instrument's effective
`contract-multiplier` is 1. Every other value, 0 at a multiplier above 1 and 2 (units of measure per time
unit) included, is refused. The dialects MUST also read `ContractMultiplier (231)` on those messages, and
the platform MUST refuse one that is not the instrument's effective `contract-multiplier`. Quantities are
never converted, and reports show contracts. Built by T-0483;
design §6.5.

#### Rule TS-1 — Which trading sessions an order is for
A FIX 4.4 or FIX 5.0 SP2 dialect MUST read the `NoTradingSessions (386)` group, `TradingSessionID (336)` and
`TradingSessionSubID (625)`, on `NewOrderSingle` and `OrderCancelReplaceRequest` and pass them to the
platform; the platform MUST take or refuse the request by them, after the dialect's refusals and T-0288's
exactness check. No value is ignored. Supported: one entry at most; 336=1 (the venue's one session, Day);
625=2, which makes the order an at-the-opening order, and 625=4, which makes it an at-the-close order, each
only with a `TimeInForce` of Day or its own auction's and not on a pegged order. Every other value, 625=3 included, and every other
shape of the group is refused. Nothing new is stored, and reports show the `TimeInForce` the order trades
with. Built by T-0485; design §6.6.

### Mass Cancels (MC)

Built by T-0487, for FIX 4.4, FIX 5.0 SP2 and FIXP. Design §6.3.

#### Rule MC-1 — Only orders that match every condition
A mass cancel cancels only the participant's own open orders, recovered ones included, that match
every condition in the request. A field that its FIX version defines for the message, and that narrows it,
is used or refused, and never ignored. On FIX 4.4 a malformed field refuses the request. Data fields are
read by their length, so what is in one is neither malformed nor a field of the message.

#### Rule MC-2 — Side
On FIX, `Side (54)` 1 cancels buys only, and 2 cancels every sell, short sales included. With no `Side`,
both are cancelled. Any other value, an empty one included, is refused.

#### Rule MC-3 — Instrument
`MassCancelRequestType (530)` 1 needs an instrument. Type 7 may name one, and then cancels only its
orders. On FIX a `Symbol`, `SecurityID` or `SecurityIDSource` that is
empty, or over 64 characters, is refused on both types, whatever MC-5's setting, even if a valid one
follows it. On FIXP an empty
one is absent. An incomplete pair is refused on all three.

#### Rule MC-4 — Every refusal is answered
A mass cancel that is refused, or fails before its report is given to the sink or its first cancel is
dispatched, cancels nothing. The venue attempts one answer, and never a second. On FIXP a request that is
answered at once is accepted only if that answer is stored. Under `CONFIRMED`, one whose report waits is
accepted once its first dispatch has been tried, or once its timer or confirmations have claimed its
report, even if nothing was dispatched. A request that the throttle queues, rejects or drops follows Feature 027: a
drop is not a refusal, and has no answer. The answer to a refusal or such a failure is
an `OrderMassCancelReport (35=r, template 12 on FIXP)` with `531=0`: `532=0` for an unsupported type, 1 for an
unknown or conflicting instrument (MC-5), else 99. If its 530 is missing, too long, or repeated on SP2, or
could not be read, it is a `BusinessMessageReject`. No answer has a type that the request did not have,
except FIXP's throttled answer to a request with no 530, which has 7. The throttle counts the request first,
except one that FIXP refuses for a missing `ClOrdID` or 530.

#### Rule MC-5 — An unknown instrument
When a request names no instrument that the venue knows, `market.session.mass-cancel.unknown-instrument`
decides the answer. `REJECT`, the default, is `531=0` and `532=1`, with the reason in `Text`. `ACCEPT` is an
accepted report with `533=0`. Nothing is cancelled with either. These are always rejected:
- with `532=1`, a pair that is another instrument's than the `Symbol`, even an unknown `Symbol`, and an
  unknown pair with a known `Symbol`;
- with `532=99`, an incomplete pair, or a source the venue does not take.

#### Rule MC-6 — The count
`TotalAffectedOrders (533)` counts only the orders that match, under each
`total-affected-semantics`. A request that matches none is accepted, with 0.

### Migration / Strangler-fig (MIG)

#### Rule MIG-1 — FIX 4.4 path extracted behind the SPI
The current `ArtioFixTranslator` + `ArtioFixDecoders` (inbound) and
`ArtioExecutionReportBuilder` (outbound) MUST be re-expressed as the
`fix.4.4.oe.standard` plugin behind the SPI.

#### Rule MIG-2 — Wire-diff parity for FIX 4.4
The strangler plugin MUST produce byte-identical framed output to the
pre-strangler path for every message in the order-entry test corpus, modulo
enumerated non-deterministic fields (`SendingTime(52)`, `MsgSeqNum(34)`, generated
`ExecID(17)`). (Mirrors F-038 MIG-2 / ADR-031 AC-4.)

#### Rule MIG-3 — Session machinery untouched
The strangler MUST NOT change `OrderContextStore`, `PreTradeValidator`, the
matching dispatch path, or the Artio session protocol handling.

### Module / Isolation (MOD)

#### Rule MOD-1 — SPI lives in the plugin API artifact
The SPI interface, manifest, neutral views, and capabilities MUST live in
`market-plugin-api` (`com.soliscode.market.api.fixoe.spi`), which `market-api`
depends on; plugin authors compile only against `market-plugin-api` (ADR 051,
T-0413; before it, the SPI was in `market-api` itself).

#### Rule MOD-2 — `market-session` stays Spring-free
Registry, plugins, and framer live in `market-session`; Spring wiring
(`OeFixConfiguration` / `OeFixProperties`) lives in `market-app`. `market-session`
MUST remain Spring-free.

#### Rule MOD-3 — N-08: a new dialect is a new jar
Adding an order-entry dialect MUST require only a new plugin jar, a `ServiceLoader`
descriptor, and a config mapping — no changes to `market-matching`,
`market-sequencer`, or the platform session machinery.

### Deployment & Lifecycle (DEP)

#### Rule DEP-1 — `ServiceLoader` discovery on the venue classpath
Plugins (in-tree and third-party) MUST be discovered via `ServiceLoader` over the
venue's class path and its plugin directory. A third-party plugin is deployed by
rebuilding it into the venue (`BOOT-INF/lib`) or by placing its jar in the directory
named by `market.plugins.directory`. The plugin author MUST compile only against the
published plugin API, `market-plugin-api`, and declare the version it was built
against (ADR 051, T-0413; before it, `market-api` and Spring Boot's `loader.path`).
Before the plugin API's 1.0 that version is `0.1.n`, and the venue loads only a
plugin that declares its own version: any other refuses start-up and is told to be
rebuilt (T-0585).

#### Rule DEP-2 — Identical plugin jars across all venue processes
Every process in a venue (primary + each standby, across all topologies) MUST load
the identical plugin-jar set. Jar divergence yields divergent effective
dictionaries and a standby that cannot reproduce the primary's wire output after
failover. (Enforcing jar parity across hosts is an operator-deployment concern.)

#### Rule DEP-3 — Fail-fast boot validation
Boot MUST fail (the venue does not start), before any session is accepted, on:
a duplicate `(formatId, schemaVersion)` (ERROR naming both jars); an
inconsistent manifest (FIXT.1.1 without `applVerId`); a malformed/unparseable
dictionary (ERROR naming the plugin); or a plugin throwing from `start()` (ERROR
naming the plugin; best-effort `stop()` on already-started plugins). Mirrors F-038.

#### Rule DEP-4 — Plugin-private configuration via `OeStartupContext`
Per-plugin configuration under `market.oe-fix.plugins.<formatId>.config.*` MUST be
delivered opaquely to the plugin through `OeStartupContext` at `start()`; the venue
MUST NOT interpret it.

## Acceptance Criteria (by implementation task)

### T-0180 — SPI + registry + FIX 4.4 strangler
- [ ] OEP-1..5, DEC-1..3, ENC-1..3, MOD-1..3, DEP-1..4 satisfied; `OeFixFormatPlugin`
  SPI + registry + `ServiceLoader` discovery + fail-fast boot validation in place.
- [ ] MIG-1..3 satisfied; `fix.4.4.oe.standard` runs the live path with a wire-diff
  parity test (MIG-2).
- [ ] `OeFixConfiguration` / `OeFixProperties` wired (`market.oe-fix.*`).

### T-0181 — Negotiation + per-session codec selection
- [ ] NEG-1..6 satisfied; Logon negotiates the dialect, per-session codec binding,
  no `FIX.4.4` literal.
- [ ] DEC-4 / CAP-2 reject paths exercised.

### T-0182 — FIX 5.0 SP2 / FIXT.1.1 order-entry dialect
- [x] `fix.5.0sp2.oe.standard` plugin (FIXT.1.1, `applVerId=9`); full order
  lifecycle over FIXT.1.1; NEG-4 (per-message `ApplVerID`). As built: design §6.2. Outbound
  messages have `1128=9`. Until T-0513 not with session replication (#491); T-0513 removed session replication, so every process has it.

### T-0183 — FIX 4.2 order-entry dialect
- [ ] `fix.4.2.oe.standard` plugin (`BeginString=FIX.4.2`); CAP-1/CAP-2 version
  deltas; full order lifecycle over FIX 4.2.
