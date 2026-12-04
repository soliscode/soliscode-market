# Feature 027 — Capacity Management / Rate Limiting: Design

## Summary

Rate limiting protects the matching engine from message floods and ensures fair access across participants. It is enforced in the session layer before commands reach the sequencer: an arrival-order gate when a message arrives, before it is translated, and the bucket check at step 11 in the `PreTradeValidator` pipeline (Feature 004). The design has a weight-based token bucket per FIX session, with venue defaults and per-session overrides of every setting; a throttle action that rejects, drops, or queues an over-limit message; disconnection on sustained breach; the FIX 5.0 SP2 throttle extension; a configurable warning threshold; and order-to-trade ratio monitoring.

This feature supersedes Rule R-1 (simple per-second counter) in Feature 004.

The 2026-10-17 revision removed the firm aggregate bucket and added the action, the queue, disconnection, a runtime master switch, per-session overrides adjustable at runtime, and the throttle extension. [requirements.md](requirements.md), "Revision 2026-10-17", says which rules changed and what is built.

## Scope

**In scope:**
- Weight-based token bucket per session with configurable capacity, refill rate, and per-message-type weights
- A master switch adjustable at runtime, and venue defaults with per-session overrides of every setting but the weights
- The throttle action: reject, drop, or queue, with a bounded queue that keeps each session's arrival order
- Disconnection after a configurable number of throttled messages in a rolling window
- Runtime adjustment of the venue defaults and the per-session overrides (Feature 039)
- The FIX 5.0 SP2 throttle extension: limits announced at logon, on request, and on change; `ThrottleInst` on orders; `ThrottleResponse`; throttle rejects as `BusinessMessageReject` with the throttle reject reasons
- Warning threshold notification via FIX `TradingSessionStatus`, or `UserNotification` with the extension
- Order-to-trade ratio monitoring with configurable enforcement (monitor or reject)
- OTR exemptions for cancels and market maker sessions
- Metrics for all rate-limiting activity

**Out of scope:**
- Aggregate limits per firm or per participant. The FIX session is the only key of the message-rate throttle
- Per-instrument or per-partition rate limits
- Runtime adjustment of the weights, the OTR window, and the extension's settings
- The throttle extension on FIX 4.2 and FIX 4.4 sessions, as user-defined fields or otherwise
- `ThrottleInst` on `Quote`, until the RFQ messages are decoded by an order-entry dialect
- Keeping queued messages across a session-layer failure

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Algorithm | Token bucket with continuous refill | Allows bursts (market-standard), simple to implement, well-understood by participants. CME, LSE, and most equity venues use token bucket. |
| Throttle key | The FIX session only | Real venues enforce the real-time throttle per session and bound a firm's total by the sessions it has bought. Aggregate limits per firm are the minority approach, and the 2026-10-17 revision removed this feature's firm bucket. |
| Counted message types | Order-entry messages only (NOS, Cancel, CancelReplace, MassCancel, QuoteRequest, Quote, QuoteResponse, QuoteCancel), every one of them reaching the throttle | Session-level messages are protocol overhead, not participant-driven load. Consistent with CME/NYSE approach. A `UserRequest` asking for the limits is not counted either. Cancels reach the throttle, even at weight 0, so that they keep their place behind a queued order. |
| Configurable weights | Per-message-type decimal weight; cancel message types (`OrderCancelRequest`, `OrderMassCancelRequest`, `QuoteCancel`) default to 0 (exempt); all others default to 1.0 (user decision, 2026-11-09) | Cancel exemption is consistent with Feature 004 Rule R-1 (cancels do not consume rate-limit tokens by default); operators may override. Inspired by Binance weight-based system. |
| Default action | Reject immediately | Rejection is the exchange standard (CME, NYSE, LSE) and the behaviour built before this revision. Drop and queue are available as configuration. |
| Queue bound | Both a length and an age | A length bound alone lets a message wait indefinitely and reach the book stale; an age bound alone lets the queue grow without limit. Each overflow or expiry is answered with a reject so the client always learns the outcome. |
| Order while queued | Strict arrival order, cancels included, decided before translation | A cancel that overtook its order would be answered as a cancel of an unknown order, and the order would then rest. The translator looks up `OrigClOrdID` before any validation, and a queued order is not yet in `OrderContextStore`, so the order must be decided before the translator runs. Keeping arrival order costs a cancel some delay, but the cancel still takes no tokens. |
| Revalidation on release | Translation and the whole pipeline again | A kill switch, halt, or suspension can happen while a message waits, and the order a cancel refers to may only exist once it is released; every check must hold when the message reaches the sequencer, not when it arrived. |
| Time of receipt | Arrival, kept with the queued copy | The message was received when it arrived; the audit trail (Feature 028) must say so. |
| Drop | Silent, counted, logged | Matches `ThrottleAction` semantics for a venue that discards. The sequence number is already accepted, so no gap is created. |
| Disconnection | Count of throttled messages in a rolling window | The usual venue measure, as in CME's logout threshold and Eurex's disconnect limit. Released messages are not counted, because queueing is the behaviour the client chose. |
| Queued messages at a venue logout | Rejected before the `Logout` | The venue still has the channel, so the client learns each message's fate. At a client logout or a lost connection there is no channel, and they are discarded. |
| Master switch | Read on each message; state always built | The switch must turn on at runtime and per session, which needs a bucket and a queue for every session whatever the boot value. A session with the switch off costs one boolean read per message. |
| Per-session overrides | Every setting but the weights, resolved field by field, adjustable at runtime | Real venues vary limits by session class; field-by-field fallback keeps an override to what differs. The weights stay venue-wide so that the extension's `ThrottleMsgTypeGrp` means the same on every session. |
| Generations | One per concern: bucket, queue, breach counter, warning, switch | A change must reset only the state it concerns. A single generation would refill every bucket on a change of a queue bound. |
| Extension scope | FIX 5.0 SP2 sessions only, decided at logon | The fields exist only from FIX 5.0 SP2; sending them as user-defined fields on FIX 4.4 would need bilateral agreement. The dialect is bound at logon, so the decision is made then. |
| Extension settings at runtime | Boot only | Changing whether a session uses the extension mid-session would change the shape of its replies under it. |
| Throttle reject with the extension | `BusinessMessageReject` with reason 8, 9, or 10, for every message type (user decision, 2026-11-09) | FIX 5.0 SP2 defines these reasons for this, and CME iLink rejects throttled messages this way. A throttled order was never acknowledged, so there is no order state for the reject to leave in doubt. `ThrottleStatus` on an `ExecutionReport` is kept for a message that was queued and released, which is what it describes. |
| ThrottleInst | The order's choice wins | It is what the standard defines the field for. Drop can only come from configuration, as `ThrottleInst` has no drop value. |
| Announcing a token bucket | Refill rate over one second; burst and other details in free text | `ThrottleParamsGrp` describes N messages per interval and cannot express a burst capacity or fractional weights. The refill rate is the sustained rate the client must keep to. |
| Announcing drop | `ThrottleAction=2` (Reject), with free text saying the message is discarded | `ThrottleAction` has no drop value; Reject is the closest, and the text corrects it. |
| Announcing a change | `UserNotification` with `UserStatus=9` | FIX defines that status for changed throttle parameters; a client should not have to poll. |
| Warning threshold | TradingSessionStatus (35=h) at configurable %, or UserNotification with `ThrottleAction=4` on extension sessions | NYSE sends warnings at 80%; gives participants time to back off before hard rejection. At most once per refill cycle to avoid flooding. |
| OTR enforcement | Configurable: MONITOR (log only) or REJECT | MiFID II requires monitoring; some venues also enforce. Making it configurable supports both. |
| OTR cancel exemption | Cancels excluded from OTR rejection | Blocking cancels creates risk; cancels are risk-reducing. Counts toward the order count for ratio calculation but are never rejected by OTR. |
| OTR market maker exemption | Market makers exempt from OTR enforcement | Market makers have structurally high OTR due to continuous quoting obligations; penalizing them would reduce liquidity. |
| Rejection does not consume tokens | Correct — rejected and dropped messages do not deduct | Prevents a burst of rejections from draining the bucket further, which would extend the rejection window unnecessarily. A queued message deducts on release. |
| Session reconnect resets session state | Yes — full bucket, empty queue, empty breach count on new Logon | A fresh session gets a fresh bucket. |
| Refill model | Continuous (fractional tokens per nanosecond) | Avoids the burst-at-second-boundary artifact of discrete per-second refill. Implementation uses `System.nanoTime()` delta to compute tokens accrued since last check. |

## Implementation Approach

### Token Bucket Implementation

#### WeightedTokenBucket

A single-threaded token bucket, one per session.

```
class WeightedTokenBucket:
    capacity: double          // maximum tokens
    refillPerSecond: double   // tokens added per second
    tokens: double            // current token count
    lastRefillNanos: long     // System.nanoTime() of last refill
    seenBucketGeneration: long

    tryConsume(weight: double) -> boolean:
        applySettingsIfChanged()
        refill()
        if tokens >= weight:
            tokens -= weight
            return true
        return false

    applySettingsIfChanged():
        if settings.bucketGeneration() == seenBucketGeneration: return
        refill()                              // accrue at the old rate up to now
        capacity = settings.capacity()
        refillPerSecond = settings.refillPerSecond()
        tokens = min(tokens, capacity)        // kept, capped; never refilled by a change
        seenBucketGeneration = settings.bucketGeneration()

    refill():
        now = System.nanoTime()
        elapsed = now - lastRefillNanos
        tokensToAdd = elapsed * refillPerSecond / 1_000_000_000
        tokens = min(capacity, tokens + tokensToAdd)
        lastRefillNanos = now
```

`tryConsume` is called only from the session's own thread, so the bucket needs no synchronization. **Changed (T-0375):** the T-0159 bucket refilled to capacity on every generation change; it now keeps its tokens, and reads only the bucket generation, so no other change touches it (Rule RL-19). A switch from off to on resets it to full through the switch generation (see "Effective Settings").

### Effective Settings

Each session resolves its settings field by field: the session's override if it has one, the venue default otherwise.

```
class SessionThrottleSettings:
    venue: RateLimitSettings                 // venue defaults, shared, runtime-mutable
    override: SessionRateLimitOverride       // this session's overrides, runtime-mutable, any field may be "inherit"

    enabled()            = override.enabled            ?: venue.enabled
    capacity()           = override.capacity           ?: venue.sessionCapacity
    refillPerSecond()    = override.refillPerSecond    ?: venue.sessionRefillPerSecond
    action()             = override.action             ?: venue.action
    queueMaxMessages()   = override.queueMaxMessages   ?: venue.queueMaxMessages
    queueMaxWaitNanos()  = override.queueMaxWaitMillis ?: venue.queueMaxWaitMillis   (converted)
    disconnect*()        = override.disconnect*        ?: venue.disconnect*
    warningThresholdPct()= override.warningThresholdPct ?: venue.warningThresholdPct

    // one generation per concern, each the sum of the venue's and the override's
    switchGeneration()   // enabled
    bucketGeneration()   // capacity, refill-per-second
    queueGeneration()    // action, queue.*
    breachGeneration()   // disconnect.*
    warningGeneration()  // warning-threshold-pct
```

A setter bumps only its own concern's generation. A component reads only the generations it depends on: the bucket reads `bucketGeneration`, the queue `queueGeneration`, the breach counter `breachGeneration`, the warning flag `warningGeneration`, and the session context `switchGeneration`. The `OrderToTradeMonitor` reads none: its window is boot-only, and no runtime change clears it (Rule RL-19). **Changed (T-0375):** `RateLimitSettings` had one generation, and both the bucket and the OTR monitor reset on any change of it.

A venue-default change bumps the venue's generation for that concern; a session whose override sets that field sees the bumped generation, re-reads the field, finds its effective value unchanged, and keeps its state. The components compare the effective value, not only the generation, before resetting anything.

`RateLimitSettings` (built, T-0159) gains the switch, action, queue, disconnection, and warning fields and the per-concern generations, and loses the firm fields. `SessionRateLimitOverride` is new: one instance per configured order-entry session (each entry of `market.sessions.list` and `market.firms[].sessions` that is not a drop-copy or market-data session), seeded from the entry's `rate-limit` block at boot, held in a registry keyed by the session's CompID pair, and handed to the session's context at logon. A session that logs on without an entry gets an override with every field "inherit".

The extension's two settings are resolved the same way, once, at logon, and are not runtime-mutable.

#### Test reset

Because a change no longer refills a bucket or clears an OTR window, resetting the runtime keys no longer restores a session's throttle state, and `TestResetService` (step 16) cannot rely on it as it did before T-0375. `RateLimitSettings.bumpGeneration`, which existed for that reset, is replaced by `requestTestReset()`, which bumps a separate test-reset generation (an atomic field of the settings) and returns. `TestResetService` calls it first, before it clears the order contexts and the books (its step 3), so that no queued message is released into the cleared books; at step 16 it resets only the rate-limit keys (venue and per-session) whose value differs from their boot default, since each RESET is broadcast and there are ten keys per configured session. It never touches a session's state itself, because that state belongs to the session's thread.

Each `SessionRateLimitContext` compares the test-reset generation on its own thread, at its next message or duty cycle, before anything else, and on a change resets itself there: full bucket, empty breach count, warning flag cleared, and the OTR window cleared. A queue that is not empty is discarded, counted, as at a client logout (Rule RL-17), not released, so that no message from one test reaches matching after the reset has cleared the books. The test-reset generation is read by nothing else, and nothing in the venue's own operation bumps it.

### Wiring and the Master Switch

`RateLimitConfiguration` (`market-app`) is no longer conditional on `market.rate-limit.enabled`: the settings holder, the runtime keys, the weight table, and the `RateLimitChecker` always exist, and every session gets a `SessionRateLimitContext` at logon. The switch is a field of the settings, read on each message. With it off, a session's cost is one boolean read per message and an empty queue's emptiness check per duty cycle.

Order-to-trade monitoring is wired whatever the switch says, and runs when `otr.max-ratio` is set (Rule RL-11). **Changed (T-0375):** both needed the switch on.

Feature 039 classified `rate-limit.enabled` as structural (class (c), "gate whole-subsystem bean creation"). This revision moves it to class (b), a live key, and removes `rate-limit.firm.enabled` (see Feature 039 design, the profile table).

### Runtime Keys

The venue-default keys extend `RateLimitKeys` (T-0159):

| Key | Type |
|-----|------|
| `rate-limit.enabled` | boolean |
| `rate-limit.session.capacity`, `rate-limit.session.refill-per-second` | integer (built) |
| `rate-limit.session.action` | `REJECT`, `DROP`, `QUEUE` |
| `rate-limit.session.queue.max-messages`, `rate-limit.session.queue.max-wait-millis` | integer |
| `rate-limit.session.disconnect.enabled` | boolean |
| `rate-limit.session.disconnect.max-throttled`, `rate-limit.session.disconnect.window-seconds` | integer |
| `rate-limit.warning-threshold-pct` | decimal: `0`, or greater than 0 and less than 100 |
| `rate-limit.otr.max-ratio` | decimal (built) |
| `rate-limit.otr.action` | `MONITOR`, `REJECT` (built) |

The firm keys (`rate-limit.firm.capacity`, `rate-limit.firm.refill-per-second`) are removed.

The per-session keys are new. For each configured order-entry session (each entry of `market.sessions.list` and `market.firms[].sessions` that is not a drop-copy or market-data session), whether or not it has a `rate-limit` block, there is one key per runtime-adjustable field: `enabled`, `capacity`, `refill-per-second`, `action`, `queue.max-messages`, `queue.max-wait-millis`, `disconnect.enabled`, `disconnect.max-throttled`, `disconnect.window-seconds`, and `warning-threshold-pct`. The key is named:

```
rate-limit.sessions.<sender>:<target>.<field>
```

`<sender>` is the entry's `sender-comp-id`, or `market.sessions.acceptor-comp-id` (default `MARKET`) when it has none; `<target>` is its `target-comp-id`. Each CompID is escaped: any character other than a letter, a digit, `.`, `_`, or `-` becomes `~` followed by its two uppercase hexadecimal digits, so that the name is safe in the admin API's path `/admin/config/{key}`, which cannot carry `/`. For example: `rate-limit.sessions.MARKET:HFT_CLIENT.capacity`.

The Feature 039 pipeline carries no null value, so the per-session keys are typed as text: the value is the field's value written as text, or `inherit` for the venue default. A key's default, which RESET restores, is the session's boot override as text, or `inherit` when it has none. All keys are `LIVE` + `IMMEDIATE` and require `VENUE_OPERATOR`. Each key validates its value against the field's range, and refuses a value outside it. Feature 039's design records the same grammar.

A change to a per-session key bumps that override's generation for the key's concern, so the change reaches the session through the same per-concern check the venue keys use.

### Rate Limit Check Flow

The check has two parts: the arrival gate, which keeps a session's arrival order, and the bucket check at step 11.

#### Arrival gate

The gate runs in the acceptor, for every counted message type (Rule RL-2), when the message arrives and before it is translated: before `OrigClOrdID` is looked up, before the duplicate-`ClOrdID` check, and before the PossDup takeover check (`takenOverResend`). Those checks run when the message is processed, which for a queued message is at release. The gate runs after the acceptor's earlier filters, the replay filter (T-0325) and the Feature 034 catalog gate, so that a message they would refuse is never queued.

```
arrivalGate(message, session):
    settings = session.throttleSettings
    queue = session.throttleQueue
    drain(session)                              // first, whatever the switch says: a switched-off
                                                // session's queue is released here, before this message
    if not settings.enabled():
        return PROCESS
    if queue.isEmpty():
        return PROCESS                          // translation, then step 11 as below
    weight = messageWeights.get(message.msgType())
    if weight == 0:
        return enqueue(message, session)        // keeps arrival order (RL-15)
    return overLimit(message, session, weight)

overLimit(message, session, weight):
    action = message.throttleInst() ?: settings.action()   // throttleInst() is null unless the extension is on (TX-5)
    switch action:
        REJECT: return throttled(message, session, REJECT_OVER_LIMIT)
        DROP:   return throttled(message, session, DROP)
        QUEUE:  return enqueue(message, session)
```

The gate reads only the raw message: its `MsgType`, its `ClOrdID` (or its type's identifier) for a rejection's reply, and on an extension session its `ThrottleInst`. It reads them in the acceptor's pre-scan of the raw bytes, which reads `ClOrdID`, `QuoteReqID`, `QuoteID`, and `MassCancelRequestType`, not through the dialect's views, which come only from a full decode.

#### Step 11

```
rateLimitCheck(message, session, released):
    settings = session.throttleSettings
    if not settings.enabled() or released:
        return otrCheck(message, session)
    weight = messageWeights.get(message.msgType())
    if weight == 0 or session.bucket.tryConsume(weight):
        checkWarningThreshold(session)
        return otrCheck(message, session)
    checkWarningThreshold(session)
    return overLimit(message, session, weight)

enqueue(message, session):
    if queue.size() >= settings.queueMaxMessages():
        return throttled(message, session, REJECT_QUEUE_FULL)
    if message.length() > ThrottleQueue.SLOT_BYTES:
        return throttled(message, session, REJECT_TOO_LARGE)
    queue.add(message, arrivalNanos, arrivalReceiptTime)
    increment metric: rate-limit.session.queued
    return HELD                                 // no reply now, no forward

throttled(message, session, cause):
    if session.breachCounter.recordAndCheck(now, settings):
        return DISCONNECT(cause)                // RL-18
    if cause == DROP:
        log WARN, increment metric: rate-limit.session.dropped
        return DROPPED                          // no reply, no forward
    increment metric: rate-limit.session.rejected (and the cause's own counter)
    return REJECT(cause)
```

The `!isCancel` bypass in `PreTradeValidator`, which skipped step 11 for cancels, is removed, so a cancel weight above 0 applies (Rule RL-2). Every order-entry type goes through the same gate and step-11 check. `NewOrderSingle` and `OrderCancelReplaceRequest` reach step 11 in `PreTradeValidator`; `OrderCancelRequest` reaches it in the cancel's translation, after its order lookups and checks and before the request changes the order's context; the RFQ messages (`QuoteRequest`, `Quote`, `QuoteResponse`, `QuoteCancel`) reach it in their translation, after their own checks and before any RFQ identifier is registered; `OrderMassCancelRequest` reaches it once decoded, before its orders are enumerated.

A message that reaches step 11 with the queue empty and finds the bucket short is enqueued from there; it has been translated, but nothing has been forwarded or stored, so the queue keeps its raw bytes and the translation is discarded and redone at release.

`PreTradeValidator` and the gate gain two results besides `PASS` and `REJECT`: `HELD`, meaning the message is in the queue and nothing is sent yet, and `DROPPED`, meaning nothing is ever sent. `DISCONNECT` is a `REJECT` that also tells the session layer to log the session out once the reject is sent. The caller must handle all four; the reply for `REJECT` and `DISCONNECT` is built by the dialect (Feature 040) from the cause, as Rules RL-6 and TX-6 describe.

The message handed to the queue must outlive the inbound buffer it was decoded from. Feature 040's inbound views are flyweights over the receive buffer, so `enqueue` copies the message's bytes into a slot the queue owns (see "Queue Storage").

### Queue Storage

Each session's context holds one `ThrottleQueue`: a ring of pre-allocated slots, each of `SLOT_BYTES` = 2,048 bytes, holding a copy of one inbound message's bytes, its length, its `MsgType`, its weight, its `ThrottleInst`, the `System.nanoTime()` at which it arrived (for expiry), and its time of receipt on the venue clock (for the audit trail). A message longer than a slot is not queued (Rule RL-14). Order-entry messages are far shorter; the bound keeps the ring's memory at `queue.max-messages` × 2 KiB per session.

The ring is sized to the session's `queue.max-messages` at logon. A runtime change to a larger bound grows it at the next check of the queue (an allocation off the hot path); a smaller bound does not shrink it (Rule RL-19).

The ring is touched only from the session's thread.

### Queue Release

The session's queue is checked on each duty cycle of the order-entry library's poll loop (after each poll), the thread that already handles the session's inbound messages, and also when each new inbound message from the session arrives, in the arrival gate:

```
drain(session):
    queue = session.throttleQueue
    if queue.isEmpty():
        return
    now = System.nanoTime()

    if not settings.enabled():
        // switched off: release everything in order, none expires (RL-19)
        while not queue.isEmpty():
            process(queue.removeHead(), released = true)
        return

    // expiry first, so an expired head never consumes tokens
    while not queue.isEmpty() and now - queue.head().arrivalNanos > settings.queueMaxWaitNanos():
        m = queue.removeHead()
        reply(throttled(m, session, REJECT_QUEUE_EXPIRED))   // may lead to a disconnection
        increment metric: rate-limit.session.queue.expired

    while not queue.isEmpty():
        m = queue.head()
        if m.weight > 0 and not session.bucket.tryConsume(m.weight):
            return                              // wait for refill
        queue.removeHead()
        record metric: rate-limit.session.queue.wait = now - m.arrivalNanos
        process(m, released = true)
```

`process(m, released = true)` hands the slot's bytes back to the translator, as if the message had just arrived but bypassing the arrival gate: the dialect decodes it, `OrigClOrdID` is looked up, the duplicate-`ClOrdID` and PossDup checks run, and `PreTradeValidator` runs from step 0 with `released` set, so that step 11 passes without a second deduction. The order's time of receipt is the slot's arrival time. The session layer then does whatever it does with an accepted or rejected message. A released message's `ExecutionReport` carries `ThrottleStatus=1` on an extension session (Rule TX-6).

A session with an empty queue costs one emptiness check per duty cycle.

### Disconnection Counter

`BreachCounter` counts throttled messages in a rolling window of `disconnect.window-seconds`, using the same second-granularity ring of slots as `OrderToTradeMonitor`, sized to the window at logon. `recordAndCheck` records one throttled message and returns `true` when the window holds more than `disconnect.max-throttled`, and only when `disconnect.enabled` is true. A runtime change to the window's length (a new `breachGeneration`) takes effect by resizing the ring at the next record, keeping the count of the seconds that still fall within the new window. A switch from off to on clears it.

When a check returns `DISCONNECT`, the session layer sends the message's reject (with `; session will be disconnected` in `Text`, or `BusinessRejectReason=9` on an extension session), then rejects each queued message (Rule RL-17), then sends `Logout` with the Rule RL-18 text, and disconnects the session. Disconnection then follows the existing path, and cancel-on-disconnect runs (Feature 008).

Any logout the venue starts (an operator's, an administrative one) rejects the queued messages first in the same way. A client's Logout, or a lost connection, discards them, counting them, as there is nothing to reply on.

### Warning Threshold

```
checkWarningThreshold(session):
    pct = settings.warningThresholdPct()
    if pct == 0:
        return
    if settings.warningGeneration() != session.seenWarningGeneration:
        session.warningFiredThisCycle = false
        session.seenWarningGeneration = settings.warningGeneration()

    bucket = session.rateLimitBucket
    utilizationPct = (bucket.tokens / bucket.capacity) * 100

    if utilizationPct < pct and not session.warningFiredThisCycle:
        if session.extensionEnabled:
            send UserNotification(35=CB): UserStatus = 6, ThrottleParamsGrp with ThrottleAction = 4 (Warning)
        else:
            send TradingSessionStatus(35=h):
                TradSesStatus = 101  // vendor-defined
        Text = "Rate limit warning: {remaining}/{capacity} tokens remaining ({pct}%)"
        session.warningFiredThisCycle = true
        increment metric: rate-limit.warning.sent

    if utilizationPct >= pct:
        session.warningFiredThisCycle = false  // eligible to fire again
```

The `warningFiredThisCycle` flag is reset when the bucket recovers above the threshold, ensuring at most one warning per depletion cycle. In `Text`, `{remaining}` is floored, and `{capacity}` and `{pct}` are rounded to integers.

### Throttle Extension

The extension is a capability of a dialect (Feature 040, Rule CAP-3). Only `fix.5.0sp2.oe.standard` declares it. At logon, when the session's dialect is bound, the session's context records `extensionEnabled = settings.extension.enabled && dialect.capabilities().throttleExtension()`. Nothing in the rate-limit code reads the dialect after that.

The dialect is responsible for:

| Direction | Message or field |
|-----------|------------------|
| Inbound decode | `ThrottleInst` (1685) on `NewOrderSingle` and `OrderCancelReplaceRequest`, exposed on the inbound views as nullable |
| Inbound decode | `UserRequest` (35=BE): `UserRequestID`, `UserRequestType`, `Username` |
| Outbound encode | `UserNotification` (35=CB) with `UserStatus` and `Text`, and `UserResponse` (35=BF) with `UserRequestID`, `Username`, `UserStatus`, and `UserStatusText`, each with `ThrottleParamsGrp` and `ThrottleMsgTypeGrp` when limits are carried |
| Outbound encode | `ThrottleResponse` on `ExecutionReport` |
| Outbound encode | `BusinessMessageReject` with `RefSeqNum`, `RefMsgType`, `BusinessRejectRefID`, `BusinessRejectReason` values 8, 9, and 10, and `Text`, for every order-entry message type |

The types that cross the SPI boundary live in `market-plugin-api`, package `fixoe.spi`, because dialect plugins compile against it only (ADR 051, Feature 040 design §9). T-0182 built them, with their decoding and encoding on FIX 5.0 SP2: `ThrottleDescription` (rate, interval, action and counted message types, with no text of its own: the notification has the text of Rule TX-4), the throttle fields of the order requests and `OeExecReportView`, and `OeThrottleExtension`. A dialect returns that from `throttleExtension()`, or `null`, as its `OeCapabilities` says. It decodes a `UserRequest` (`OeUserRequestView`, `OeUserRequestSink`) and encodes a `UserNotification` and a `UserResponse` (`OeUserNotificationView`, `OeUserResponseView`). The rate-limit code in `market-session` builds a `ThrottleDescription` and hands it to the dialect to encode: at logon for the logon notification, on each `UserRequest`, and after each runtime change of the session's announced limits (Rule TX-4), from the session's effective settings at that moment.

The RFQ messages are not behind the order-entry SPI (Feature 040 design §3.1). Their throttle rejects on an extension session are `BusinessMessageReject` messages, which the RFQ path already sends; it sets the reason to 8, 9, or 10 from the session's `extensionEnabled`. `ThrottleInst` on a `Quote` is not read.

`UserRequest` handling sits in the session layer next to the other administrative paths and does not pass through the arrival gate or `PreTradeValidator`, so it is never rate-limited. "The session's own user" is the client's CompID (its `SenderCompID`); a `UserRequest` naming another `Username` is answered with `UserStatus=3`, and one of a type other than 4 or 5 with `UserStatus=6` (Rule TX-3).

T-0182 built the FIX 5.0 SP2 dialect and the types above; T-0376 built the behaviour.

#### As built (T-0376)

`FixThrottleExtension` (market-session) sends what the extension adds; `ArtioThrottle`, `RateLimitChecker` and the acceptor's `FixThrottleHost` use it. What T-0376 decided where the rules leave it open:

- **Whether a session uses it** is recorded on its `SessionRateLimitContext` at logon, from its effective `extension.enabled` and its dialect's `OeCapabilities.throttleExtension()`. A session taken over offline (T-0269) is decided again, and announced, at its participant's Logon, in that Logon's dialect. FIXP sessions never use it.
- **`ThrottleInst` is read in the acceptor's pre-scan of the raw message** (`InboundOrderContext`), on every arrival, and handed to the gate and to step 11. Only `0` and `1` are instructions; any other value is none, and the dialect refuses an unreadable one when it decodes the message. A queued message is re-scanned at release.
- **The rejects.** On an extension session every throttle reject, of every order-entry type, is a `BusinessMessageReject` with `RefSeqNum` (the message's `MsgSeqNum`), `RefMsgType`, `BusinessRejectRefID` and the Rule RL-6 `Text`: reason `9` for the message that triggers a disconnection, else `10` for a `NewOrderSingle` or `OrderCancelReplaceRequest` that carried `ThrottleInst=0` (whatever rejected it: its instruction, a full queue that a weight-0 replace had to join, or its expiry or the venue's logout while it was queued), and `8` for everything else. The reason says what the message carried, not why it was rejected: the `Text` gives the cause. The reason is taken from the message's own bytes, read again when it is rejected. A throttled `NewOrderSingle` no longer takes an order id on such a session, and a throttled `OrderMassCancelRequest` gets no `35=r`.
- **`ThrottleResponse`.** As a `NewOrderSingle`, `OrderCancelRequest` or `OrderCancelReplaceRequest` is released from the queue, its session and `ClOrdID` are marked (`ReleasedRequests`, held by `OeOutboundSender`). The first `ExecutionReport` with that `ClOrdID` on the session carries `ThrottleStatus=1`, and the request's `ThrottleInst` when it had one; an `OrderCancelReject` with it takes the mark and carries nothing. A report sent again with `PossResend=Y` carries none. The marks are in memory only, and a session's go at its disconnection: after a gateway's loss (ADR 056) a report sent again carries no `ThrottleResponse`. While nothing is marked, a report's check is one emptiness test.
- **A runtime change** is looked for every 100 ms on the order-entry library's poller, for each session with the extension: a change of the generation of its switch, bucket, action and queue, or disconnection settings (not the warning threshold) sends a `UserNotification` with `UserStatus=9`.
- **The group and its text.** `ThrottleNoMsgs` is `refill-per-second` rounded to a whole number, over one second; a refill that is not whole is stated in the text. `ThrottleMsgTypeGrp` lists the types with a weight above 0, in order. The text is `Burst capacity <n>.`, then `Refill <x> per second.` when it is not whole, `35=<type> counts <w>.` for each weight other than 0 and 1, `Over-limit messages are queued: at most <n>, for at most <ms> ms.` under `QUEUE` or `Over-limit messages are discarded without reply.` under `DROP`, and `Disconnect after <n> throttled messages in <s> s.` when that is on. With the throttle off: no group, and `No throttle applies.`
- **A `UserRequest`** on a session without the extension, FIX 4.4 sessions included, is still answered with `35=j`, `380=3`.
- `ArtioQueryRequests` took the acceptor's answers to `OrderMassStatusRequest`, `SecurityListRequest` and `SecurityDefinitionRequest`, unchanged, to keep `ArtioMarketAcceptor` under Checkstyle's file length.

### Order-to-Trade Ratio Monitor

#### OrderToTradeMonitor

Maintains per-session rolling counters using a circular buffer of second-granularity slots spanning the configured window.

```
// One instance per participantId, shared across all sessions belonging to the same firm.
// Stored in ParticipantOtrRegistry (a ConcurrentHashMap<participantId, OrderToTradeMonitor>)
// looked up by the session thread on each message. All mutations are synchronized on the
// monitor instance — multiple sessions from the same firm may call recordOrder/recordTrade
// concurrently from different session threads.
class OrderToTradeMonitor:
    windowSeconds: int
    orderSlots: long[windowSeconds]   // orders accepted per second
    tradeSlots: long[windowSeconds]   // fills received per second
    currentSlotIndex: int
    lastSlotEpochSecond: long

    synchronized recordOrder():
        advanceSlots()
        orderSlots[currentSlotIndex]++

    synchronized recordTrade():
        advanceSlots()
        tradeSlots[currentSlotIndex]++

    synchronized currentRatio() -> double:
        advanceSlots()
        totalOrders = sum(orderSlots)
        totalTrades = sum(tradeSlots)
        if totalTrades == 0: return Double.POSITIVE_INFINITY
        return totalOrders / totalTrades

    // caller must hold monitor lock
    advanceSlots():
        nowSecond = the current epoch second (RealTime, as built)
        elapsed = nowSecond - lastSlotEpochSecond
        if elapsed <= 0: return
        // Zero out slots for elapsed seconds (up to windowSeconds)
        for i in 1..min(elapsed, windowSeconds):
            idx = (currentSlotIndex + i) % windowSeconds
            orderSlots[idx] = 0
            tradeSlots[idx] = 0
        currentSlotIndex = (currentSlotIndex + elapsed) % windowSeconds
        lastSlotEpochSecond = nowSecond
```

As built, the monitor is one per session context, not per `participantId` (#377), and no settings change resets it; it is cleared only by the test reset (see requirements.md, "What is built").

#### OTR Check

The OTR check runs **after** the token bucket check passes (still within step 11):

```
otrCheck(message, session):
    if otrMaxRatio is not configured:
        return PASS

    if message is OrderCancelRequest:
        return PASS  // cancels never rejected by OTR

    if session.participantRole == MARKET_MAKER:
        return PASS  // market makers exempt

    ratio = participantOtrRegistry.get(session.participantId).currentRatio()
    update metric: rate-limit.otr.current = ratio

    if ratio > otrMaxRatio:
        increment metric: rate-limit.otr.breach
        if otrAction == REJECT:
            return REJECT("Rate limit exceeded: order-to-trade ratio " + ratio)
        else:
            log warning: "OTR breach for session {}: ratio={}"
            return PASS

    return PASS
```

For a released message, the OTR check runs in its second pass, when step 11 is reached again.

#### OTR Counter Updates

- `recordOrder()` is called when a `NewOrderSingle`, `OrderCancelRequest`, or `OrderCancelReplaceRequest` **passes** every pre-trade check and is forwarded to the sequencer. Rejected messages (by any pre-trade check, not just rate limiting) are not counted. A queued message is counted when it is released and forwarded. As built, only `NewOrderSingle` calls it (#377).
- `recordTrade()` is called when the session layer processes a `MatchingEvent` with `ExecType=Fill` or `ExecType=PartialFill` for this session.

Both calls are dispatched from the session thread and are `synchronized` on the shared `OrderToTradeMonitor` instance. Because all sessions for a firm must reside in the same session-layer process (see same-process constraint in architecture.md §5.6), contention is bounded by the number of sessions per firm and is acceptable. The `synchronized` block is narrowly scoped to `advanceSlots()` + a single slot increment — contention duration is sub-microsecond.

### Message Weight Resolution

Message weights are resolved at startup from config and stored in a lookup table keyed by FIX `MsgType`:

```
class MessageWeightTable:
    weights: Map<String, Double>  // MsgType -> weight

    // Loaded from market.rate-limit.weights.* config; a weight left out takes its type's default
    // (0 for 35=F, 35=q, 35=Z; 1.0 for the others)
    // MsgTypes not in the table are not rate-limited (weight 0)
    // Session-level messages (35=A, 35=5, 35=0, 35=1, 35=2, 35=3, 35=4) and UserRequest (35=BE) are never added

    getWeight(msgType: String) -> double:
        return weights.getOrDefault(msgType, 0.0)
```

`OrderMassCancelRequest` (35=q) is added, keyed by `market.rate-limit.weights.mass-cancel`. The defaults of `weights.cancel` and `weights.quote-cancel` change from `1.0` to `0` (Rule RL-2).

At boot, and at each runtime change of a session's capacity, the session layer logs a WARN for each session whose effective capacity is below the largest weight, since such a message can never be accepted.

### Session State Lifecycle

| Event | Action |
|-------|--------|
| Logon | Resolve the session's override; create `WeightedTokenBucket` at full capacity, an empty `ThrottleQueue`, and an empty `BreachCounter`, whatever the switch says; record `extensionEnabled` from the bound dialect; send the logon `UserNotification` if the extension and `notify-on-logon` are on |
| Message received | The arrival gate (drain, then order), then translation and the rate-limit check at step 11 |
| Duty cycle | Drain the queue |
| Runtime change | Each component applies the changes of its own concern on its next use (Rule RL-19); on an extension session, a change of the announced limits sends a `UserNotification` with `UserStatus=9` |
| Throttled message passes the disconnection limit | Send the reject, reject the queued messages, `Logout`, disconnect |
| Venue-initiated logout | Reject the queued messages, then `Logout` |
| Client logout / connection lost | Discard queued messages without reply, counting them; discard bucket, queue, and counter |
| Reconnect (new Logon) | New bucket at full capacity, empty queue, empty counter |

### Removing the Firm Bucket

Done in T-0375. `FirmTokenBucket`, `FirmTokenBucketRegistry`, the firm fields of `RateLimitSettings` and `RateLimitKeys`, `RateLimitProperties.Firm`, the firm branch of `SessionRateLimitContextFactory` and `RateLimitChecker`, the `rate-limit.firm.rejected` metric, and their tests are removed. The refund of session tokens on a firm rejection went with them.

`MarketConfigValidator` refuses to start when the environment contains any `market.rate-limit.firm.*` property (`enabled`, `capacity`, `refill-per-second`, `allow-lazy-buckets`, or any other name with that prefix in an enumerable property source, relaxed forms included), naming the key. It runs whatever `market.rate-limit.enabled` says. The check reads the raw property sources, because Spring's record binding ignores a property with no field. The same boot check refuses a venue default, weight, or per-session override out of range, a per-session one naming `session <sender>-><target> rate-limit.<field>`.

### Integration with Feature 004

The bucket check replaces the existing `RateLimiter` (Rule R-1) in `PreTradeValidator`, and stays at step 11. The arrival gate runs before translation, so before step 0.

```
PreTradeValidator step 11:
    // Old: simple per-second token counter (Rule R-1)
    // New: weight-based token bucket, throttle action, OTR (Feature 027)
    result = rateLimitCheck(message, session, released)
    if result != PASS: return result     // REJECT, DISCONNECT, DROPPED, or HELD
    // proceed to step 12
```

## Data Flow

A message over the limit under action `QUEUE`, released later:

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Thread
    participant PTV as PreTradeValidator
    participant STB as Session Token Bucket
    participant Q as Throttle Queue
    participant SEQ as Sequencer

    FC->>SL: NewOrderSingle
    SL->>Q: arrival gate (queue empty)
    SL->>PTV: translate, validate (steps 0 to 11)
    PTV->>STB: tryConsume(weight)
    STB-->>PTV: false (bucket empty)
    PTV->>Q: enqueue (copy of the message, arrival time)
    PTV-->>SL: HELD
    Note over SL: no reply yet
    FC->>SL: OrderCancelRequest for it
    SL->>Q: arrival gate (queue not empty) - enqueue behind the order
    SL->>Q: drain on duty cycle
    Q->>STB: tryConsume(weight)
    STB-->>Q: true (refilled)
    Q->>SL: release the order - translate, validate from step 0, step 11 passes
    SL->>SEQ: forward command
    SEQ-->>SL: accepted
    SL-->>FC: ExecutionReport (ThrottleStatus=1 with the extension)
    Q->>SL: release the cancel - its order is now known
    SL->>SEQ: forward cancel
```

A session passing its disconnection limit:

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Thread
    participant PTV as PreTradeValidator
    participant BC as Breach Counter

    FC->>SL: NewOrderSingle (over the limit)
    SL->>PTV: validate
    PTV->>BC: recordAndCheck
    BC-->>PTV: limit passed
    PTV-->>SL: DISCONNECT
    SL-->>FC: reject with "session will be disconnected" (BusinessMessageReject reason 9 with the extension)
    SL-->>FC: a reject for each queued message
    SL-->>FC: Logout
    Note over SL: cancel-on-disconnect runs
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Session bucket exhausted, action `REJECT` | Message rejected with "Rate limit exceeded: session message rate" | Standard rejection; tokens refill over time |
| Session bucket exhausted, action `DROP` | Message discarded without reply, logged, counted | Configured silent discard |
| Session bucket exhausted, action `QUEUE` | Message queued; released when tokens refill | Configured queueing |
| Queue not empty, any message arrives | Over the limit; a weight-0 message always queued | Arrival order (RL-15) |
| Queue full | Arriving message rejected ("queue full") | The queue is bounded so that memory and delay are bounded |
| Message longer than a queue slot | Rejected ("message too large to queue") | Slots are fixed-size and pre-allocated |
| Queued message older than the queue allows | Removed and rejected ("queued message expired") | A message must not reach the book stale |
| Released message fails an earlier check | Rejected by that check | Revalidation from step 0 |
| Disconnection limit passed | Reject with disconnection notice, queued messages rejected, `Logout`, disconnect | Configured escalation |
| Venue logs the session out with messages queued | Each rejected, then `Logout` | The client learns each message's fate |
| Client logs out, or connection lost, with messages queued | Messages discarded without reply, counted | No session to reply on |
| Session layer fails with messages queued | Lost, never answered | Out of scope; as for any message in flight at a failure |
| OTR exceeded in MONITOR mode | Warning logged, metric incremented, message accepted | Monitoring only; no blocking |
| OTR exceeded in REJECT mode | NewOrderSingle/CancelReplace rejected; OrderCancelRequest accepted | Cancels are risk-reducing and never blocked |
| Throttle switched off | All messages pass; no tokens consumed; queued messages released | Graceful no-op |
| Setting out of range, at boot or at runtime | Refused, naming the session and the field | A throttle with no valid limit is a configuration error |
| `market.rate-limit.firm.*` present | Venue refuses to start, naming the key | Removed keys are refused, not ignored |

## Open Questions

None. The name grammar of the per-session runtime keys, left open by the design, was decided by T-0375 (see "Runtime Keys").

## Class Summary

| Class | Module | Description |
|-------|--------|-------------|
| `WeightedTokenBucket` | `market-session` | Single-threaded token bucket with configurable capacity, refill rate, and weight-based consumption (built; keeps its tokens on a change, reads the bucket generation only) |
| `MessageWeightTable` | `market-session` | Lookup table mapping FIX MsgType to consumption weight (built; gains mass cancel, cancel defaults 0) |
| `RateLimitSettings` | `market-session` | Venue defaults, runtime-mutable, with one generation per concern (built; gains the switch, action, queue, disconnection, and warning fields, loses the firm fields) |
| `SessionRateLimitOverride` | `market-session` | One session's overrides, runtime-mutable, any field "inherit" (new) |
| `SessionThrottleSettings` | `market-session` | A session's effective settings, resolved field by field (new) |
| `ArtioThrottle` | `market-session` | Runs the arrival gate in the acceptor before translation, acts on its outcome, drains and releases the queue, and carries out disconnections and venue logouts on the poller thread (new) |
| `SessionRateLimitContext` | `market-session` | One session's throttle state: bucket, queue, breach counter, warning, OTR monitor (built; extended) |
| `ThrottleQueue` | `market-session` | A session's ring of queued message copies (new) |
| `BreachCounter` | `market-session` | Rolling count of throttled messages for disconnection (new) |
| `OrderToTradeMonitor` | `market-session` | Rolling-window order-to-trade ratio tracker (built; no longer reset by settings changes) |
| `RateLimitChecker` | `market-session` | The arrival gate's decision, the step-11 check (bucket, action, queue, disconnection, warning threshold, OTR), and queue expiry (built; extended) |
| `RateLimitKeys` | `market-session` | Runtime keys for the venue defaults and the per-session overrides (built; extended) |
| `ThrottleDescription` | `market-plugin-api` (`fixoe.spi`) | Dialect-independent description of a session's limits for the extension (the type: T-0182; its use: T-0376) |
| `MarketConfigValidator`, `RateLimitSettingsValidator` | `market-app` | Refuse the retired `market.rate-limit.firm.*` keys and out-of-range settings at boot (built; extended, and new) |
| `RateLimitConfiguration` | `market-app` | Wires the throttle unconditionally (built; no longer conditional on the switch) |
| `FirmTokenBucket`, `FirmTokenBucketRegistry` | `market-session` | Removed |

The `market-session` classes are annotation-free. Wiring and config binding happen in `market-app`. The extension's encoding and decoding live in the FIX 5.0 SP2 dialect plugin (Feature 040), against the SPI types in `market-api`.

## Allocation Considerations

Rate limiting runs in the session layer, which is **not** on the allocation-free hot path (the hot path is inbound queue -> matching -> outbound queue). Standard Java objects, `synchronized` blocks, and `System.nanoTime()` calls are acceptable here.

The `OrderToTradeMonitor` circular buffer, the `ThrottleQueue` ring, and the `BreachCounter` ring are pre-allocated at logon and reused for the session's lifetime. Queueing a message copies its bytes into a pre-allocated slot, so it allocates nothing per message; growing the ring after a runtime change allocates once. A released message is decoded from its slot by the dialect's flyweight views, as an arriving one is from the receive buffer.

## Acceptance Criteria

All acceptance criteria are defined in [requirements.md](requirements.md) (AC-RL-01 through AC-RL-76; AC-RL-10 to AC-RL-14, AC-RL-26, and AC-RL-30 were removed with the firm bucket).
