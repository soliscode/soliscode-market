# Feature Implementation Design: 027 — Capacity Management / Rate Limiting

> Source: docs/system-design/features/027-rate-limiting/
> Status: Built (T-0375; the FIX 5.0 SP2 throttle extension, TX-1 to TX-8, T-0376), except the OTR gaps of OTR-1 and OTR-3 (#377). See the requirements' "What is built".

---

## Summary

Feature 027 is a weight-based token bucket per FIX session, enforced in `market-session`. Each session's settings are the venue defaults (`market.rate-limit.*`) overridden field by field by the session's own `rate-limit` block, and every field but the weights and the extension's is adjustable at runtime, for the venue and per session (Feature 039). An over-limit message is rejected, dropped, or queued; a session's queue keeps its arrival order, cancels included; a session that keeps breaching can be disconnected. A warning `TradingSessionStatus` and an order-to-trade ratio check complete it.

The throttle is wired whatever `market.rate-limit.enabled` says at boot: every order-entry session gets its state at logon, and the switch is read on each message. The firm bucket of the first build is removed, and its keys are refused at boot.

No change to `market-matching`, `market-api`, `market-transport` or the SBE schema. A released message's receipt time reaches the audit trail through the order context, as any message's does.

---

## Affected Modules

| Module | Change |
|--------|--------|
| `market-session` | The throttle: settings, overrides, bucket, queue, breach counter, checker, the acceptor's throttle runner, runtime keys and reloader; the acceptor's gate and duty cycle; step 11 for every order-entry type |
| `market-app` | Unconditional wiring (`RateLimitConfiguration`), the venue and per-session properties, Micrometer metrics, the boot checks (`RateLimitSettingsValidator`), the library poller's after-poll hook |

---

## Classes

All `market-session` classes are in `com.soliscode.market.session` and annotation-free.

### Settings and overrides

| Class | What it is |
|-------|-----------|
| `RateLimitAction` | Enum `REJECT`, `DROP`, `QUEUE` (Rule RL-12) |
| `RateLimitSettings` | The venue defaults: switch, capacity, refill rate, action, queue bounds, disconnection, warning threshold, OTR ratio and action. `volatile` values; one atomic generation per concern (switch, bucket, queue, breach, warning), each setter bumping only its own; a separate test-reset generation bumped by `requestTestReset()`. Nested record `Defaults` holds the boot values |
| `SessionRateLimitOverride` | One session's overrides, any field `null` (inherit), with the same per-concern generations; the two extension fields have no setter. Nested record `Values` holds the boot overrides; `inheritAll()` for a session with no entry |
| `SessionRateLimitOverrides` | Registry of the configured sessions' overrides keyed by CompID pair (`find(sender, target)`); the set of sessions is fixed at boot |
| `SessionThrottleSettings` | A session's effective settings, resolved field by field on each read; each concern's generation is the sum of the venue's and the override's |
| `SessionOverrideField` | The ten runtime-adjustable per-session fields: key suffix, parse and range check of the text value (`inherit` for the venue default), boot text, apply |
| `RateLimitRanges` | The ranges (integer >= 1, warning threshold `0` or in (0, 100), weight >= 0), used at boot and at runtime |

### Per-session state

| Class | What it is |
|-------|-----------|
| `WeightedTokenBucket` | Continuous fractional refill. Reads capacity and refill rate from suppliers when the bucket generation changes; a change keeps its tokens, capped at the new capacity. `reset()` fills it (logon, switch off to on, test reset) |
| `ThrottleQueue` | Ring of 2,048-byte slots (`SLOT_BYTES`), each a copy of one message with its packed `MsgType`, weight, arrival on `System.nanoTime()` (expiry, wait metric) and on the venue clock (receipt time). Sized to `queue.max-messages` at logon, grows once on a runtime raise (`ensureCapacity`), never shrinks |
| `BreachCounter` | Throttled messages in a rolling window of one-second slots; resized at the next record when the window changes |
| `OrderToTradeMonitor` | Rolling-window OTR, one per session context (OTR-1's keying per `participantId` is #377). No settings change resets it; `clear()` is called by the test reset only |
| `SessionRateLimitContext` | One session's state: effective settings, bucket, queue, breach counter, warning state, OTR monitor, and the outcome of the throttle for the message being processed (`Outcome`: `NONE`, `HELD`, `DROPPED`, `REJECTED`, `DISCONNECT`, with a `ThrottleCause`). `sync()` applies the switch and test-reset generations on the session's thread. Publishes queue depth, utilisation and OTR ratio for the metric gauges |
| `SessionRateLimitContextFactory` | Creates a session's context at logon whatever the switch says, with an OTR monitor when `otr.max-ratio` is set; `warnIfCapacityBelowWeights()` logs the WARN for the venue default and each configured session whose capacity is below the largest weight. Nested record `ExtensionDefaults` holds the extension's venue defaults |
| `ThrottleCause` | The causes with their Rule RL-6 texts, `DISCONNECT_SUFFIX` and the Logout `LOGOUT_TEXT` |

### Decisions and the acceptor

| Class | What it is |
|-------|-----------|
| `MessageWeightTable` | `MsgType` to weight for 35=D, F, G, q, R, S, AJ, Z; the cancel types default to 0, the others to 1. `isCounted()`, `maxWeight()` |
| `RateLimitChecker` | `gate()` (the arrival-order gate, Rule RL-15), `check()` (step 11: bucket, action, queue bounds, breach count, warning; then OTR on 35=D and 35=G only), `expired()` (a queued message's expiry). Records the outcome on the context; sends nothing. Nested enum `OtrAction` |
| `ArtioThrottle` | Package-private. Runs the throttle for `ArtioMarketAcceptor` on the order-entry library's poller thread: `beforeArrival()` (pending requests, `sync()`, drain), `gate()` and `afterMessage()` (acts on the outcome: queue, drop, reject, disconnect), `step11()` for the mass cancel, `dutyCycle()` (expiry, release, warnings, requests), `requestVenueLogout()` (a logout asked from another thread, made on the poller thread after the queue is rejected). Each session registers a `ThrottleHost` (public, one per session; T-0438, Feature 042 THR-2): the acceptor's `FixThrottleHost` for a FIX session, which processes released messages and sends rejects, warnings and the Logout. A message reaches it as a `QueuedRequest` (frame, protocol, `MsgType`, FIXP number), and the queue keeps each one's protocol and number |
| `RateLimitMetrics` | The Rule RL-9 metrics as an interface, each per session; `NOOP` records nothing |

### Runtime keys

| Class | What it is |
|-------|-----------|
| `RateLimitKeys` | The Feature 039 keys, built per boot so each default is the boot value. Venue keys: `rate-limit.enabled`, `rate-limit.session.{capacity, refill-per-second, action, queue.max-messages, queue.max-wait-millis, disconnect.enabled, disconnect.max-throttled, disconnect.window-seconds}`, `rate-limit.warning-threshold-pct` (Double), `rate-limit.otr.max-ratio`, `rate-limit.otr.action`. Per-session keys (record `SessionKey`): `rate-limit.sessions.<sender>:<target>.<field>`, typed `String`, CompIDs escaped by `escape()` (any character other than a letter, digit, `.`, `_`, `-` becomes `~` and two uppercase hex digits). All `LIVE` / `IMMEDIATE`, `VENUE_OPERATOR`; each validates its range |
| `RateLimitConfigReloader` | Subscribes a listener per key and copies the value into `RateLimitSettings` or the session's `SessionRateLimitOverride`; after a capacity change it calls `warnIfCapacityBelowWeights()` |
| `RateLimitKeysRegistrar` | Registers the keys with the `ConfigKeyCatalog` |

The per-session keys exist for each configured order-entry session: every entry of `market.firms[].sessions[]` and `market.sessions.list[]` except `DROP_COPY` and `MARKET_DATA` sessions, whether or not it has a `rate-limit` block. The sender is the entry's `sender-comp-id`, or `market.sessions.acceptor-comp-id` (default `MARKET`). The value is the field's value as text, or `inherit`; the key's default is the boot override as text, or `inherit`. Example: `rate-limit.sessions.MARKET:HFT_CLIENT.capacity`.

### Moved out of the size-limited files (unchanged)

| Class | From | What it is |
|-------|------|-----------|
| `InboundOrderContext` | `ArtioMarketAcceptor` | The acceptor's pre-scan of the raw message: `ClOrdID`, `OrigClOrdID`, `Symbol`, `Side`, and since T-0375 `QuoteReqID` (131) and `QuoteID` (117), for the rejects' identifiers. A mass cancel's reject is made from its dialect's view instead (`ThrottledMassCancel`, T-0487); only its `ClOrdID` comes from the scan, when the dialect cannot decode it |
| `OeRejectSender` | `ArtioMarketAcceptor` | The acceptor's reject senders: `ExecutionReport` rejects, `OrderCancelReject`, `QuoteStatusReport` refusals, `BusinessMessageReject` |
| `OeOrderMappings` | `ArtioFixTranslator` | The translator's static mappings of FIX values (side, order type, peg type, auction order types, feature catalog) |

### Removed

`FirmTokenBucket`, `FirmTokenBucketRegistry`, `RateLimitProperties.Firm`, the firm branches of `SessionRateLimitContextFactory` and `RateLimitChecker`, the session-token refund on a firm rejection, the `rate-limit.firm.rejected` metric, and the reset of `OrderToTradeMonitor` on a settings generation (it has `clear()`).

---

## Message Flow

All of it runs on the order-entry library's poller thread, the thread Artio delivers the sessions' messages on.

1. **Arrival.** `ArtioMarketAcceptor.onMessage` runs the replay filter (T-0325) and the Feature 034 catalog gate, then `ArtioThrottle.beforeArrival()`: the session's pending test reset and switch change are applied (`sync()`), and its queue is drained, so that what it releases goes ahead of the new message.
2. **Gate.** For a counted type (`MessageWeightTable.isCounted`), `ArtioThrottle.gate()` calls `RateLimitChecker.gate()` before the PossDup takeover check and before translation. With the switch off or the queue empty, the message goes on. Otherwise a weight-0 message is queued, and any other gets the session's action. A message arriving after the venue has decided to log the session out is not taken, and is logged.
3. **Translation and step 11.** The translator runs the type's checks and step 11 (`PreTradeValidator.rateLimitStep`, which calls `RateLimitChecker.check`):

   | Type | Where step 11 runs |
   |------|--------------------|
   | 35=D, 35=G | `PreTradeValidator.validate`, step 11 |
   | 35=F | `ArtioFixTranslator`'s cancel translation, after its order lookups and checks, before the request changes the order context |
   | 35=R, S, AJ, Z | `ArtioFixTranslator`'s RFQ translations, after their own checks, before `openRfq`, `newQuote` or the `QuoteRespID` claim registers any id |
   | 35=q | `ArtioMarketAcceptor`'s mass-cancel path (`ArtioThrottle.step11`), after the request is decoded, before its orders are enumerated |

   A throttled message's translator sends nothing (`RateLimitChecker.throttled`); a message the bucket finds short with the queue empty is queued from there, its translation discarded.
4. **Outcome.** `ArtioThrottle.afterMessage()` reads the context's outcome: `HELD` copies the raw bytes into the queue; `DROPPED` logs at WARN (session, `MsgType`, id) and counts; `REJECTED` sends the Rule RL-6 reply for the type through `OeRejectSender`; `DISCONNECT` sends that reply with `; session will be disconnected`, rejects each queued message with the "discarded at logout" text, sends `Logout` with `Message rate limit exceeded: session disconnected`, and disconnects (cancel-on-disconnect runs).
5. **Duty cycle.** `SessionArtioLibraryConfiguration` gives the order-entry library's poller (`MdArtioLibraryConfiguration.LibraryPoller`) the after-poll hook `ArtioMarketAcceptor::throttleDutyCycle`, which calls `ArtioThrottle.dutyCycle()`: for each session with messages queued, expiry first (`RateLimitChecker.expired`), then release while the bucket holds the head's weight; with the switch off, everything is released at once and nothing expires. Pending warnings are sent, and venue logouts asked from other threads are made.
6. **Release.** `ThrottleHost.process` hands the slot's bytes, as a `QueuedRequest`, back to the session's protocol past the gate: re-scanned, translated and validated from step 0, with step 11 passing without a second deduction (`SessionRateLimitContext.beginRelease`). The order context's receipt timestamp is the slot's arrival time.

### Replies (Rule RL-6, FIX 4.4)

| Type | Reply |
|------|-------|
| 35=D | `ExecutionReport` `ExecType=8`, `OrdRejReason=0` |
| 35=F, 35=G | `OrderCancelReject` `CxlRejReason=99` |
| 35=q | `OrderMassCancelReport` `MassCancelResponse=0`, `MassCancelRejectReason=99`. On FIX, `BusinessMessageReject` `380=4` when the dialect cannot decode it, or its `MassCancelRequestType` (530) is missing, too long or (SP2) repeated (T-0487) |
| 35=R, S, AJ, Z | `BusinessMessageReject` `380=4`, `BusinessRejectRefID` the `QuoteReqID` (R), `QuoteID` (S, Z) or `QuoteRespID` (AJ) |

### Logouts

A logout the venue starts through the acceptor's `disconnectSession` (membership session removal) goes through `ArtioThrottle.requestVenueLogout()` and is made on the poller thread after the session's queued messages are rejected. A client logout or a lost connection reaches `ArtioThrottle.unregister()`, which discards the queue without reply, counted in `rate-limit.session.queue.discarded` and logged.

### Warning (Rule RL-8)

`SessionRateLimitContext.checkWarning()` decides; `ArtioThrottle` sends `TradingSessionStatus` (35=h) with `TradSesStatus=101` and `Text="Rate limit warning: <remaining>/<capacity> tokens remaining (<pct>%)"`, the remaining tokens floored, capacity and percentage rounded to integers. At most once per cycle; the cycle starts again when the effective threshold changes.

### Test reset

`TestResetService.resetAll()` first calls `RateLimitSettings.requestTestReset()`. Each session applies it in `sync()`, on its own thread, at its next message or duty cycle: full bucket, empty breach count, warning cleared, OTR window cleared, queue discarded and counted. At step 16 it resets only the rate-limit keys whose value differs from their boot default: each RESET is broadcast, and there are ten keys per configured session.

---

## Wiring (`market-app`, `com.soliscode.market.app.config`)

| Class | What it is |
|-------|-----------|
| `RateLimitConfiguration` | Unconditional (no longer `@ConditionalOnProperty` on the switch): `RateLimitSettings`, `SessionRateLimitOverrides` (from `FirmsProperties` and `SessionsProperties`), `RateLimitKeys` and its registrar, `MessageWeightTable`, `RateLimitMetrics` (Micrometer when a `MeterRegistry` exists, else `NOOP`), `RateLimitChecker`, `SessionRateLimitContextFactory`, `RateLimitConfigReloader` |
| `RateLimitProperties` | `market.rate-limit.*`: `enabled`; `session` (capacity, refill-per-second, action, `queue`, `disconnect`, `extension`); `weights` (`massCancel` added); `warning-threshold-pct`; `otr`. `defaults()` and `extensionDefaults()` give the venue defaults with every documented default filled in |
| `SessionRateLimitProperties` | The per-session `rate-limit` block on `SessionsProperties.SessionConfig` (also used by the firms' session entries): the Rule RL-3 fields, each `null` to inherit |
| `MicrometerRateLimitMetrics` | The Rule RL-9 metrics, tagged `session` with the session's key `FIX.4.4:<SenderCompID>-><TargetCompID>`. The gauges `rate-limit.session.queue.depth`, `rate-limit.session.utilization` and `rate-limit.otr.current` read values the session's thread publishes |

`com.soliscode.market.app.RateLimitSettingsValidator`, run by `MarketConfigValidator` with its other checks, refuses at boot:

- any `market.rate-limit.firm.*` property (`enabled`, `capacity`, `refill-per-second`, `allow-lazy-buckets`, or any name with that prefix in an enumerable property source, relaxed forms included), whatever the switch says, naming the key. Spring's record binding ignores a property with no field, so the check reads the property sources;
- any venue default, weight or per-session override out of range, a per-session one naming `session <sender>-><target> rate-limit.<field>`.

---

## Configuration

`requirements.md` "Configuration" is the reference, and `docs/tech-design/reference/settings.md` the generated catalog. New in T-0375: `market.rate-limit.session.action` (`REJECT`), `.queue.max-messages` (100), `.queue.max-wait-millis` (1000), `.disconnect.enabled` (false), `.disconnect.max-throttled` (100), `.disconnect.window-seconds` (10), `.extension.enabled` (false), `.extension.notify-on-logon` (true), `market.rate-limit.weights.mass-cancel` (0), and the per-session `market.sessions.list[].rate-limit.*` and `market.firms[].sessions[].rate-limit.*`. Changed: `weights.cancel` and `weights.quote-cancel` default to 0; `warning-threshold-pct` is `0` or in (0, 100). Removed and refused: `market.rate-limit.firm.*`.

The extension settings resolve per session; a session uses the extension only on a dialect that has it (Rule TX-1, AC-RL-67). `FixThrottleExtension` sends its messages (T-0376; the system design's "Throttle Extension", "As built").

---

## Concurrency

The session state (`SessionRateLimitContext` and its parts) is touched only on the order-entry library's poller thread. Runtime changes are written on the command-draining thread (the REST thread in Topology A, the broadcast tailer in B and C) into `volatile` fields with atomic generations, and applied by each component on its next use. A venue logout asked from another thread is queued to the poller thread (`requestVenueLogout`). The metric gauges read values the poller thread publishes.

## Allocation

The session layer is not on the allocation-free hot path. Queueing copies bytes into a pre-allocated slot and allocates nothing; growing the ring after a runtime raise allocates once. The bucket, breach counter and OTR rings are allocated at logon.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 004 — Pre-Trade Checks | Supersedes Rule R-1 at step 11; Rule R-1F removed; released messages validated again from step 0 |
| 008 — Cancel on Disconnect | Runs when Rule RL-18 disconnects a session |
| 010 — Observability | Metrics through Micrometer |
| 020 — Kill Switch | Checked at step 0, so it applies to released messages |
| 028 — Order Audit Trail | A released message's receipt time is its arrival |
| 039 — Runtime Configuration | Venue and per-session runtime keys |
| 040 — Order-Entry FIX Dialects | The throttle extension needs the FIX 5.0 SP2 dialect (T-0182, T-0376) |
