# Feature 027 — Capacity Management / Rate Limiting: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Supersedes Rule R-1 in [Feature 004](../004-pre-trade-checks/requirements.md) with a weight-based token bucket per session, a configurable throttle action (reject, drop, or queue), disconnection on sustained breach, the FIX 5.0 SP2 throttle extension, warning thresholds, and order-to-trade ratio monitoring.

---

## Revision 2026-10-17

This revision makes the FIX session the only key of the message-rate throttle, and adds the throttle action, the queue, disconnection on sustained breach, per-session overrides of every setting, runtime adjustment of the venue defaults and of those overrides, and the FIX 5.0 SP2 throttle extension.

| Change | Rules |
|--------|-------|
| Added | RL-12 to RL-17 (throttle action, drop, queue), RL-18 (disconnection), RL-19 (runtime adjustment), TX-1 to TX-8 (throttle extension) |
| Changed | RL-1 (every order-entry message type reaches the throttle, cancels and RFQ messages included), RL-2 (the cancel types' default weight, the mass cancel weight), RL-3 (every setting but the weights can be overridden per session), RL-6 (rejects for queue overflow, queue expiry, and disconnection), RL-9 (new metrics), RL-11 (the master switch, now adjustable at runtime and per session) |
| Removed | RL-4 and RL-5 (the firm aggregate bucket and its per-firm override), AC-RL-10 to AC-RL-14, AC-RL-26, AC-RL-30 |
| Unchanged | RL-7, RL-8 (except where TX-7 changes its delivery), RL-10, OTR-1 to OTR-3 |

Two decisions in this revision are the user's (2026-11-09): the cancel types' weights default to `0` (Rule RL-2), and on a session with the throttle extension a throttled message is rejected with a `BusinessMessageReject`, as FIX 5.0 SP2 and CME iLink do (Rule TX-6).

### What is built

As of T-0375 (2026-11-09):

| Part | State |
|------|-------|
| RL-1 | Built. Every order-entry message type reaches the throttle, cancels and RFQ messages included (see "Where the rate-limit step runs" below) |
| RL-2 | Built, `mass-cancel` included. The cancel types default to `0`, every other type to `1.0` |
| RL-3 | Built. Each entry of `market.sessions.list[]` and `market.firms[].sessions[]` can carry a `rate-limit` block; fields are resolved one at a time; an override out of range is refused at boot |
| RL-4 and RL-5 (removal) | Built. The firm bucket is gone, and any `market.rate-limit.firm.*` key is refused at boot, whatever the switch says |
| RL-6 | Built for every order-entry type and every cause, with the texts above |
| RL-7 | Built |
| RL-8 | Built. The warning is a `TradingSessionStatus` with `TradSesStatus=101`; `<remaining>` is floored, `<capacity>` and `<pct>` are rounded to integers. The at-most-once cycle starts again when the effective threshold changes |
| RL-9 | Built. The metrics are registered when the venue has a metrics registry, tagged with the session |
| RL-11 | Built. The throttle is wired whatever `market.rate-limit.enabled` says at boot, and the switch is read on each message |
| RL-12 to RL-19 | Built |
| TX-1 to TX-8 | Designed, not built (#376). The FIX 5.0 SP2 order-entry dialect they need is built, with the extension's types, decoding and encoding (Feature 040, T-0182). The `extension.*` settings bind and resolve per session but have no effect (AC-RL-67) |
| OTR-1 | Partly built (#377). One monitor per session context, not per `participantId`; only `NewOrderSingle` is counted, not `OrderCancelReplaceRequest` or `OrderCancelRequest`. The window's default is 60 seconds |
| OTR-2 | Built, with `Text="Rate limit exceeded: order-to-trade ratio <ratio>"`. It runs whenever `otr.max-ratio` is set, whatever the master switch says |
| OTR-3 | Partly built (#377). Cancels are never rejected by the OTR check; there is no market-maker exemption |

#### Where the rate-limit step runs

The arrival-order gate (Rule RL-15) runs for every order-entry message when it arrives, before it is translated. The bucket check (step 11) runs at a point that depends on the message type, always before the message changes any venue state:

| Message type | Step 11 runs |
|--------------|--------------|
| `NewOrderSingle`, `OrderCancelReplaceRequest` | In the pre-trade validation pipeline, at step 11 |
| `OrderCancelRequest` | In the cancel's translation, after its order lookups and checks, before the request changes the order's context |
| `QuoteRequest`, `Quote`, `QuoteResponse`, `QuoteCancel` | In their translation, after their own checks, before any RFQ identifier is registered |
| `OrderMassCancelRequest` | After the request is decoded, before its orders are enumerated |

---

## Rules

### Rule RL-1 — Weight-Based Token Bucket (Per-Session)

Each FIX session is allocated a token bucket with:

- **Capacity** (`market.rate-limit.session.capacity`): maximum tokens the bucket can hold (also the initial fill). Determines burst allowance.
- **Refill rate** (`market.rate-limit.session.refill-per-second`): tokens added per second. Tokens are added continuously (not in a single burst at the start of each second). The bucket never exceeds capacity.

Each inbound order-entry message consumes tokens equal to its **message weight**. If the bucket contains fewer tokens than the message weight, the message is over the limit, and the throttle action (Rule RL-12) applies.

The order-entry message types are those of Rule RL-2. Every one of them reaches the throttle, whatever its weight, so that a weight above `0` applies to it and a weight-0 message keeps its place in a session's arrival order (Rule RL-15). Session-level messages (Logon, Logout, Heartbeat, TestRequest, ResendRequest, SequenceReset, Reject) and the throttle extension's `UserRequest` (Rule TX-3) are never rate-limited.

Rate limiting protects the matching engine from message floods and ensures fair access across participants. Enforcement occurs in the session layer before commands reach the sequencer.

The FIX session is the only key of the message-rate throttle. There is no aggregate limit per firm or per participant.

### Rule RL-2 — Configurable Message Weights

Each message type has a configurable weight. The cancel message types (`OrderCancelRequest`, `OrderMassCancelRequest`, `QuoteCancel`) default to `0` (exempt); every other order-entry message type defaults to `1.0`. A weight left out of the configuration takes its type's default, whether or not other weights are set.

| Message Type | Config Key | Default Weight |
|-------------|------------|----------------|
| `NewOrderSingle` (35=D) | `market.rate-limit.weights.new-order` | `1.0` |
| `OrderCancelRequest` (35=F) | `market.rate-limit.weights.cancel` | `0` |
| `OrderCancelReplaceRequest` (35=G) | `market.rate-limit.weights.cancel-replace` | `1.0` |
| `OrderMassCancelRequest` (35=q) | `market.rate-limit.weights.mass-cancel` | `0` |
| `QuoteRequest` (35=R) | `market.rate-limit.weights.quote-request` | `1.0` |
| `Quote` (35=S) | `market.rate-limit.weights.quote` | `1.0` |
| `QuoteResponse` (35=AJ) | `market.rate-limit.weights.quote-response` | `1.0` |
| `QuoteCancel` (35=Z) | `market.rate-limit.weights.quote-cancel` | `0` |

Weights are decimal values >= 0. A weight of `0` means the message type consumes no tokens and is never over the limit. A weight-0 message still keeps its place in a session's arrival order while that session has messages queued (Rule RL-15). Cancel message types are exempt by default because cancels are risk-reducing: blocking a cancel can increase firm exposure and is operationally dangerous. This default is consistent with Feature 004 Rule R-1, which explicitly states that `OrderCancelRequest` does not consume a rate-limit token. Operators may set a cancel weight > 0 to apply limits to cancels, but doing so should be documented in the operator runbook as a non-standard configuration with associated operational risk.

**Changed from the built defaults:** T-0280 made every weight left out `1.0`. This revision makes `weights.cancel` and `weights.quote-cancel` default to `0`. No client saw a change from it, because before T-0375 cancels skipped the rate-limit step and `QuoteCancel` was never rate-limited. An operator who set a cancel weight above `0` sees it applied for the first time.

Weights are venue-wide. They cannot be overridden per session.

### Rule RL-3 — Per-Session Override

Every throttle setting except the message weights can be overridden for an individual session. A session uses its override for a field if it has one, and the venue default for that field otherwise:

```yaml
market:
  sessions:
    list:
      - sender-comp-id: MARKET
        target-comp-id: HFT_CLIENT
        rate-limit:
          enabled: true
          capacity: 500
          refill-per-second: 200
          action: QUEUE
          queue:
            max-messages: 200
            max-wait-millis: 250
          disconnect:
            enabled: true
            max-throttled: 500
            window-seconds: 10
          warning-threshold-pct: 20
          extension:
            enabled: true
            notify-on-logon: false
```

| Field | Venue default key |
|-------|-------------------|
| `enabled` | `market.rate-limit.enabled` |
| `capacity`, `refill-per-second` | `market.rate-limit.session.*` |
| `action` | `market.rate-limit.session.action` |
| `queue.max-messages`, `queue.max-wait-millis` | `market.rate-limit.session.queue.*` |
| `disconnect.enabled`, `disconnect.max-throttled`, `disconnect.window-seconds` | `market.rate-limit.session.disconnect.*` |
| `warning-threshold-pct` | `market.rate-limit.warning-threshold-pct` |
| `extension.enabled`, `extension.notify-on-logon` | `market.rate-limit.session.extension.*` |

Fields are resolved one at a time: a session that overrides only `capacity` uses the venue's refill rate, action, and so on. Every field has a venue default (see "Configuration"), so every session has an effective value for every field. An override value outside a field's range is refused at boot, naming the session and the field, and refused when set at runtime (Rule RL-19).

### Rule RL-4 — Removed

The firm aggregate bucket is removed. The FIX session is the only key of the message-rate throttle (Rule RL-1). The keys `market.rate-limit.firm.*` are refused at boot, whether or not the throttle is on: a configuration that contains any of them fails to start, naming the key.

### Rule RL-5 — Removed

The per-firm override of the firm bucket is removed with Rule RL-4.

### Rule RL-6 — Rejection Response

When a message is rejected by the throttle (over the limit under action `REJECT`, queue full, queue expiry, an order's `ThrottleInst` under Rule TX-5, or the venue logging the session out with messages queued under Rule RL-17), the session receives the rejection for that message's type:

| Message Type | Rejection |
|-------------|-----------|
| `NewOrderSingle` | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text` as below |
| `OrderCancelReplaceRequest` | `OrderCancelReject` with `CxlRejReason=99`, `Text` as below |
| `OrderCancelRequest` | `OrderCancelReject` with `CxlRejReason=99`, `Text` as below |
| `OrderMassCancelRequest` | `OrderMassCancelReport` with `MassCancelResponse=0` (cancel request rejected), `MassCancelRejectReason=99`, `Text` as below. On FIX its `ClOrdID` (up to 1,024 characters) and type are those the session's dialect reads. If it cannot give the `ClOrdID`, that is the acceptor's scan's. One whose type is missing, too long or (on SP2) repeated, or that cannot be decoded or read, gets a `BusinessMessageReject` (35=j) with `BusinessRejectReason=4` (T-0487) |
| `QuoteRequest` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text` as below |
| `Quote` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text` as below |
| `QuoteResponse` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text` as below |
| `QuoteCancel` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text` as below |

| Cause | `Text` |
|-------|--------|
| Over the limit, action `REJECT`, or `ThrottleInst=0` | `Rate limit exceeded: session message rate` (as built) |
| Queue full (Rule RL-14) | `Rate limit exceeded: session message rate, queue full` |
| Too large to queue (Rule RL-14) | `Rate limit exceeded: session message rate, message too large to queue` |
| Waited longer than the queue allows (Rule RL-14) | `Rate limit exceeded: session message rate, queued message expired` |
| Still queued when the venue logs the session out (Rule RL-17) | `Rate limit exceeded: session message rate, queued message discarded at logout` |
| The message that triggers a disconnection (Rule RL-18) | the text for its cause, followed by `; session will be disconnected` |

The reject codes pass through the venue's reject-code mapper (ADR 021) as other rejects do. On a session with the throttle extension on, Rule TX-6 replaces these rejections with a `BusinessMessageReject` carrying the extension's reject reasons.

> **Note on cancel message types:** `OrderCancelRequest`, `OrderMassCancelRequest`, and `QuoteCancel` default to weight `0` (Rule RL-2) and are therefore never over the limit under the default configuration. The rejection rows above for them apply only if the operator has set their weight to a value > 0, or when they are rejected from the queue. Operators who set a cancel weight accept the operational risk of blocking risk-reducing cancel messages. A weight-0 message can still be rejected as a queue overflow or a queue expiry, because it keeps its place in the queue (Rule RL-15).

### Rule RL-7 — Rejection Does Not Consume Tokens

A message that is rejected or dropped by the throttle does not deduct tokens from the bucket. This prevents a single burst from draining the bucket on rejections alone. A queued message deducts its tokens when it is released (Rule RL-16), not when it is queued.

### Rule RL-8 — Warning Notification (Optional)

If the session's effective `warning-threshold-pct` (decimal, greater than 0 and less than 100) is set, the session layer sends a warning when the session bucket falls below that percentage of capacity. `0`, the default, means no warning.

The warning is delivered as a FIX `TradingSessionStatus` (35=h) with:
- `TradSesStatus=101` (vendor-defined: rate limit warning)
- `Text="Rate limit warning: <remaining>/<capacity> tokens remaining (<pct>%)"`.

The warning is sent **at most once** per refill cycle. After the bucket refills above the threshold, the warning becomes eligible to fire again.

On a session with the throttle extension on, the warning is delivered as Rule TX-7 describes instead.

### Rule RL-11 — Master Switch

`market.rate-limit.enabled` turns the message-rate throttle on or off for the venue, and a session's `rate-limit.enabled` override turns it on or off for that session (Rule RL-3). When the throttle is off for a session, its messages are never over the limit, nothing is queued, rejected, or dropped by the throttle, no disconnection happens under Rule RL-18, and no warning is sent. Default: `false`.

The switch can be changed at runtime, for the venue and for each session (Rule RL-19). So every session has its throttle state (bucket, queue, breach count) whatever the switch says at boot, and the switch is read on each message. **Changed:** the switch was a boot-time setting, with no rate-limit state at all when it was off.

The switch covers Rules RL-1 to RL-18 and TX-1 to TX-8. Order-to-trade ratio monitoring (Rules OTR-1 to OTR-3) has its own setting, `market.rate-limit.otr.max-ratio`, and does not depend on the switch. **Changed:** before T-0375 it ran only when the switch was on.

### Rule RL-12 — Throttle Action

What happens to a message that is over the limit is set by the session's effective `action`:

| Action | Config value | Behaviour |
|--------|-------------|-----------|
| Reject | `REJECT` | The message is rejected (Rule RL-6). |
| Drop | `DROP` | The message is discarded without reply (Rule RL-13). |
| Queue | `QUEUE` | The message is held until the bucket has tokens for it (Rules RL-14 to RL-16). |

Default: `REJECT`.

A message is over the limit when the bucket holds fewer tokens than its weight, or when its session already has messages queued (Rule RL-15). On a session with the throttle extension on, an order's `ThrottleInst` can choose the action for that message (Rule TX-5).

### Rule RL-13 — Drop

A dropped message is discarded: nothing is sent back to the session, and the message never reaches the sequencer. Its FIX sequence number has already been accepted by the session layer and stays consumed; no gap or resend follows. Each drop is logged at WARN with the session and the message's `MsgType` and `ClOrdID` (or the type's equivalent identifier), and counted in `rate-limit.session.dropped` (Rule RL-9).

### Rule RL-14 — Queue

Each session has at most one queue, which holds its over-limit messages in arrival order. The queue has two bounds, both configurable:

- **`queue.max-messages`**: the most messages the queue may hold. A message that arrives to be queued when the queue is full is rejected (Rule RL-6, queue full). Default: `100`.
- **`queue.max-wait-millis`**: the longest a message may wait. A queued message that reaches this age before it is released is removed from the queue and rejected (Rule RL-6, queued message expired). Default: `1000`.

Both values are integers >= 1. A queued message is answered once, either when it is released and processed or when it is rejected.

The queue holds a copy of each message, of at most 2,048 bytes. A message that is to be queued and is longer is not queued: it is rejected (Rule RL-6, too large to queue).

### Rule RL-15 — Arrival Order While Queued

While a session has any messages queued, every order-entry message that arrives from it is over the limit, whatever its weight and whatever the bucket holds, so that no message overtakes an earlier one. A weight-0 message that arrives while the queue is not empty always joins the queue, whatever the session's action, so that a cancel is never processed before the order it cancels. A message with weight > 0 that arrives while the queue is not empty is handled by the session's action: queued under `QUEUE`, rejected under `REJECT`, and dropped under `DROP`. Under Rule TX-5, an order's `ThrottleInst` can override that action.

The order is decided before anything else about the message is checked: a cancel or replace of a queued order joins the queue behind it, and is not answered as a cancel of an unknown order.

A session's queue can be non-empty under action `REJECT` or `DROP` only through Rule TX-5, or after a runtime change of action (Rule RL-19).

### Rule RL-16 — Release

A queued message is released when it is at the head of the queue and the bucket holds at least its weight. Releasing deducts its weight from the bucket. A weight-0 message at the head is released as soon as it reaches the head.

A released message is processed as if it had just arrived: it is translated and checked from the start, so that its `OrigClOrdID` is looked up then, its `ClOrdID` is checked for a duplicate then, and the whole `PreTradeValidator` pipeline runs from step 0, so that a kill switch, halt, suspension, or other change that happened while it waited still applies. Its rate-limit step passes without a second deduction. The result of that pass is the reply the session receives. An accepted message is then counted for order-to-trade ratio monitoring (Rule OTR-1) as any accepted message is.

A released message's time of receipt, for the audit trail (Feature 028) and for any check that uses it, is when it arrived, not when it was released.

### Rule RL-17 — Queue on Logout or Disconnect

When the venue logs a session out (under Rule RL-18, by an operator, or for any other reason of its own), it first rejects each queued message, in order, with the Rule RL-6 rejection for a message discarded at logout. None reaches the sequencer.

When the client logs out or the connection is lost, the queued messages are discarded without reply, as there is no session to reply on. None reaches the sequencer.

When the session layer stops or fails, its queues are lost with it, and their messages are never answered. A client that reconnects learns an order's fate as it would for any message in flight at a failure: the order is unknown to the venue.

Each discarded or rejected message is counted in `rate-limit.session.queue.discarded` (Rule RL-9), and the count is logged at WARN with the session. Cancel-on-disconnect (Feature 008) applies only to resting orders, and a queued message is not one.

### Rule RL-18 — Disconnection on Sustained Breach (Optional)

If the session's effective `disconnect.enabled` is `true`, the session is logged out when more than `disconnect.max-throttled` of its messages are throttled within a rolling window of `disconnect.window-seconds`. A message counts as throttled when it is rejected under Rule RL-6 (over the limit, queue full, too large to queue, or queued message expired) or dropped under Rule RL-13. A message that is queued and later released does not count.

When the count passes the limit:

1. The message that passed it receives its rejection (Rule RL-6), with `; session will be disconnected` added to `Text`, even when the action is `DROP`. On a session with the extension on, that rejection is a `BusinessMessageReject` with `BusinessRejectReason=9` (Rule TX-6).
2. The session's queued messages are rejected (Rule RL-17).
3. The session layer sends `Logout` (35=5) with `Text="Message rate limit exceeded: session disconnected"`, and the session is disconnected. Cancel-on-disconnect (Feature 008) applies to the session's resting orders.

The count and its window start empty at each logon. The session may log on again at once.

| Field | Values | Default |
|-------|--------|---------|
| `disconnect.enabled` | boolean | `false` |
| `disconnect.max-throttled` | integer >= 1 | `100` |
| `disconnect.window-seconds` | integer >= 1 | `10` |

### Rule RL-19 — Runtime Adjustment

The following settings are adjustable at runtime through the Feature 039 pipeline, both as venue defaults and as per-session overrides: `enabled`, `capacity`, `refill-per-second`, `action`, `queue.max-messages`, `queue.max-wait-millis`, `disconnect.enabled`, `disconnect.max-throttled`, `disconnect.window-seconds`, and `warning-threshold-pct`. A change takes effect on an active session on its next message, and on its queue at the next check of the queue (design.md, "Queue Release"). A value outside a field's range is refused.

- **A per-session key exists for each configured order-entry session**, in `market.sessions.list` or `market.firms[].sessions` (key names: design.md, "Runtime Keys"). Its boot value is the session's override, or "inherit" when the session has none. Setting a per-session key to "inherit" makes the session use the venue default for that field. RESET restores the boot value.
- **A change of venue default** reaches every active session that has no override for that field, and no other.
- **A change resets only the state it concerns**, and only on the sessions whose effective value changes:

| Change | Effect on an active session's state |
|--------|-------------------------------------|
| `enabled`, off to on | Full bucket, empty breach count |
| `enabled`, on to off | Queued messages are released at once, in order, each through Rule RL-16's processing but without token deduction |
| `capacity` | The bucket keeps its tokens, capped at the new capacity; it is not refilled |
| `refill-per-second` | The bucket keeps its tokens and refills at the new rate from then on |
| `action` | Applies to messages that arrive afterwards. Messages already queued stay queued, and are released or expire under Rules RL-14 and RL-16 |
| `queue.max-messages` lowered below a queue's length | No queued message is removed. Arriving messages that would be queued are rejected until the queue is shorter than the new bound |
| `queue.max-wait-millis` | Applies to messages already queued, measured from when each was queued |
| `disconnect.*` | Applies to the next throttled message. The window's existing count is kept |
| `warning-threshold-pct` | Applies to the next message. The at-most-once rule (Rule RL-8) starts again |

No change touches the order-to-trade ratio window (Rule OTR-1), or any other session's state.

- **On a session with the extension on**, a change of its effective `enabled`, `capacity`, `refill-per-second`, `action`, `queue.*`, or `disconnect.*` sends a `UserNotification` with its new limits (Rule TX-4). When its throttle is off, the notification carries no `ThrottleParamsGrp`, and its `Text` says that no throttle applies.

The weights (Rule RL-2), the order-to-trade ratio window, and the throttle extension's settings (`extension.enabled`, `extension.notify-on-logon`) are read at boot only.

### Rule TX-1 — Throttle Extension Switch

The session's effective `extension.enabled` (Rule RL-3) turns on the FIX throttle extension, the throttle fields that FIX 5.0 SP2 added in its extension packs (FIX Latest). The extension applies only to a session whose order-entry dialect supports it. Of the dialects Feature 040 defines, only `fix.5.0sp2.oe.standard` (FIXT.1.1 / FIX 5.0 SP2) does. On a FIX 4.2 or FIX 4.4 session the setting has no effect: the session gets the responses of Rules RL-6 and RL-8, and no extension field is sent or read. Whether a session uses the extension is decided at logon, when its dialect is bound, and holds for the life of the session. Default: `false`.

The extension's fields are, by tag: `ThrottleStatus` (1609), `NoThrottles` (1610), `ThrottleAction` (1611), `ThrottleType` (1612), `ThrottleNoMsgs` (1613), `ThrottleTimeInterval` (1614), `ThrottleTimeUnit` (1615), `NoThrottleMsgType` (1618), `ThrottleMsgType` (1619), `ThrottleInst` (1685), and `ThrottleCountIndicator` (1686). They make up the `ThrottleParamsGrp`, `ThrottleMsgTypeGrp`, and `ThrottleResponse` components. `BusinessRejectReason` (380) values `8`, `9`, and `10` are the extension's reject reasons. The extension also uses `UserRequestType` (924) value `5` (request throttle limit) and `UserStatus` (926) value `9` (throttle parameters changed).

### Rule TX-2 — Announcing the Limits at Logon

If the session's effective `extension.notify-on-logon` is `true`, the market sends an unsolicited `UserNotification` (35=CB) right after the session's Logon response, with `UserStatus` (926) `1` (logged in) and the session's limits (Rule TX-4). Default: `true`.

### Rule TX-3 — Answering a UserRequest

On a session with the extension on, a `UserRequest` (35=BE) is answered with a `UserResponse` (35=BF) that echoes its `UserRequestID` (923) and `Username` (553):

| `UserRequestType` (924) | `Username` | Answer |
|-------------------------|-----------|--------|
| `4` (request individual user status) or `5` (request throttle limit) | the session's own: the client's CompID, its `SenderCompID` | `UserStatus` (926) `1` (logged in) and the session's limits (Rule TX-4) |
| `4` or `5` | any other | `UserStatus` `3` (user not recognised), no limits |
| any other | any | `UserStatus` `6` (other), `UserStatusText` (927) `Unsupported UserRequestType` |

This is so whatever `extension.notify-on-logon` says. A `UserRequest` is not rate-limited (Rule RL-1). On a session without the extension, `UserRequest` is handled as before this revision.

### Rule TX-4 — Contents of the Throttle Group

The `ThrottleParamsGrp` carries one throttle, built from the session's effective settings:

| Field | Value |
|-------|-------|
| `NoThrottles` (1610) | `1` |
| `ThrottleType` (1612) | `0` (Inbound Rate) |
| `ThrottleNoMsgs` (1613) | `refill-per-second` |
| `ThrottleTimeInterval` (1614) | `1` |
| `ThrottleTimeUnit` (1615) | `0` (Seconds) |
| `ThrottleAction` (1611) | `2` (Reject) for `REJECT` and `DROP`, `0` (Queue inbound) for `QUEUE` |
| `ThrottleMsgTypeGrp` | One `ThrottleMsgType` (1619) for each order-entry message type with weight > 0 |

The message's free text states what the group cannot: the bucket's capacity, every weight other than `0` and `1`, the queue bounds when the action is `QUEUE`, the disconnection threshold when it is on, and, when the action is `DROP`, that over-limit messages are discarded without reply. For example: `Burst capacity 500. Over-limit messages are discarded without reply. Disconnect after 500 throttled messages in 10 s.` The free text is `Text` (58) on a `UserNotification` and `UserStatusText` (927) on a `UserResponse`, which has no `Text`.

The group describes the limits in force when the message is sent. After a runtime change of the session's limits (Rule RL-19), the market sends a `UserNotification` with `UserStatus` (926) `9` (throttle parameters changed) and the new group, whatever `extension.notify-on-logon` says. When the change switches the session's throttle off, the notification carries no `ThrottleParamsGrp`, and its `Text` says that no throttle applies.

### Rule TX-5 — ThrottleInst on an Order

On a session with the extension on, a message that can carry `ThrottleInst` (1685) and does so chooses the action for itself if it is over the limit: `0` (reject if throttle limit exceeded) rejects it, and `1` (queue if throttle limit exceeded) queues it. This overrides the session's action for that message, including `DROP`. A message without `ThrottleInst` gets the session's action. A message queued by `ThrottleInst=1` is subject to Rules RL-14 to RL-16 as any queued message is.

Of the message types the market accepts, `NewOrderSingle` and `OrderCancelReplaceRequest` carry `ThrottleInst`. `Quote` may carry it in FIX 5.0 SP2, but the RFQ messages are not decoded by an order-entry dialect (Feature 040 design §3.1), so the market does not read it on a `Quote`; a `Quote` gets the session's action. A weight-0 message that arrives while the queue is not empty joins the queue, whatever its `ThrottleInst` says (Rule RL-15).

On a session without the extension, `ThrottleInst` is not a field of the dialect and is not read.

### Rule TX-6 — Responses With the Extension

On a session with the extension on, a message rejected by the throttle, of any order-entry type and for any cause of Rule RL-6, is answered with a `BusinessMessageReject` (35=j) in place of the rejection Rule RL-6 gives it on other sessions:

| Field | Value |
|-------|-------|
| `RefSeqNum` (45) | the message's `MsgSeqNum` |
| `RefMsgType` (372) | the message's `MsgType` |
| `BusinessRejectRefID` (379) | the message's `ClOrdID`, or its type's equivalent identifier (`QuoteReqID` for a `QuoteRequest`, `QuoteID` for a `Quote` or `QuoteCancel`, `QuoteRespID` for a `QuoteResponse`) |
| `BusinessRejectReason` (380) | `9` (throttle limit exceeded, session will be disconnected) for the message that triggers a disconnection (Rule RL-18); otherwise `10` (throttled messages rejected on request) when the message carried `ThrottleInst=0`; otherwise `8` (throttle limit exceeded) |
| `Text` (58) | the Rule RL-6 text for its cause |

A throttled order is never acknowledged, so no order exists for the reject to leave in doubt; the client matches the reject to its order by `RefMsgType` and `BusinessRejectRefID`. This is what CME iLink does, and what FIX 5.0 SP2 defines these reasons for.

An `ExecutionReport` that answers a message released from the queue carries the `ThrottleResponse` component: `ThrottleStatus` (1609) `1` (queued due to throttle limit exceeded), and `ThrottleInst` (1685) echoing the message's instruction when it had one. Other `ExecutionReport`s carry no `ThrottleResponse`.

### Rule TX-7 — Warning With the Extension

On a session with the extension on, the warning of Rule RL-8 is sent as a `UserNotification` (35=CB) with `UserStatus` (926) `6` (other), the throttle group of Rule TX-4 with `ThrottleAction` (1611) set to `4` (Warning), and the `Text` of Rule RL-8. No `TradingSessionStatus` is sent for it. The warning's threshold and its at-most-once rule are those of Rule RL-8.

### Rule TX-8 — Dependency on the FIX 5.0 SP2 Dialect

T-0182 built the FIX 5.0 SP2 order-entry dialect (Feature 040). Rules TX-1 to TX-7 are #376's. Until then no session can use the extension, and a configuration that turns it on starts and behaves as Rule TX-1 describes for FIX 4.2 and 4.4 sessions. The dialect must decode `ThrottleInst` and `UserRequest`, and encode `UserNotification`, `UserResponse`, `ThrottleResponse`, and `BusinessMessageReject` with `BusinessRejectReason` values `8` to `10`, as capabilities of the dialect. Feature 040 records these as Rule CAP-3.

### Rule OTR-1 — Order-to-Trade Ratio Monitoring

`OrderToTradeMonitor` tracks, per `participantId`, a rolling window of:
- **Order count**: number of `NewOrderSingle`, `OrderCancelRequest`, and `OrderCancelReplaceRequest` messages accepted (not rejected) within the window.
- **Trade count**: number of fill events (`ExecType=Fill` or `ExecType=PartialFill`) received for the participant within the window.

The ratio is computed as `orderCount / tradeCount`. If `tradeCount` is zero, the ratio is treated as infinite.

The rolling window duration is configurable: `market.rate-limit.otr.window-seconds` (default: 60; 0 or less means the default).

> **Cancel/replace event count:** An `OrderCancelReplaceRequest` counts as **1 order event** in the OTR numerator — not 2. Although a cancel/replace atomically cancels the prior order version and creates a new one, it is a single message and a single "order modification" in the sense of MiFID II RTS 6 Article 17 ("orders submitted, including order modifications and cancellations"). Counting it as 2 would double-penalize modifications and is inconsistent with every major EU-regulated venue.

> **Zero-fill IOC:** An IOC order that reaches the matching layer and is expired with no fill (`ExecType=Expired`) is an accepted order — it passed all pre-trade checks. It increments the OTR order count by 1. It produces no fill event, so the trade count is not incremented. The OTR ratio increases. This is intentional and correct under MiFID II RTS 6: the participant submitted an order that consumed exchange resources without producing a trade. The inflated ratio correctly reflects aggressive marketable-IOC activity.

> **OTR monitor scope — per `participantId`, not per `SenderCompID`:** `OrderToTradeMonitor` is keyed on `participantId` (the stable participant identity from `ParticipantRegistry`), not on `SenderCompID` (FIX session identity). A participant with multiple concurrent sessions has all messages counted against the same rolling window. A session reconnect (new `Logon`, with or without `ResetSeqNumFlag=Y`) **does not reset the OTR window**. The window advances purely by elapsed time. Resetting on reconnect would allow a participant to game OTR enforcement by disconnecting when approaching the threshold — this is not compliant with MiFID II RTS 6 Article 17, which measures OTR per investment firm.

> **RFQ messages excluded from OTR:** `QuoteRequest`, `Quote`, and `QuoteResponse` are not counted in the OTR order count or trade count. OTR monitoring targets order stuffing in the continuous order book — submitting and cancelling large volumes of orders with no intent to trade. RFQ messages are part of a bilateral negotiated workflow with a fundamentally different character; a `QuoteRequest` is an inquiry, not a firm order placement, and `Quote`/`QuoteResponse` are negotiation steps rather than speculative commitments. Excluding RFQ messages is consistent with the approach taken by major EU-regulated hybrid CLOB+RFQ venues (Euronext, Deutsche Börse Xetra, LSE) and reflects ESMA's focus of MiFID II RTS 6 OTR monitoring on continuous order book activity. Fills resulting from RFQ executions are also excluded from the OTR trade count for symmetry.

> **Queued messages:** A message queued by the throttle (Rule RL-14) is counted when it is released and accepted (Rule RL-16), not when it is queued. A queued message that expires, overflows, or is discarded is not counted.

### Rule OTR-2 — OTR Enforcement (Configurable)

If `market.rate-limit.otr.max-ratio` is configured:

| Enforcement mode | Config value | Behaviour |
|-----------------|-------------|-----------|
| `MONITOR` | `market.rate-limit.otr.action=MONITOR` | Log a warning and increment `rate-limit.otr.breach` metric; no rejection |
| `REJECT` | `market.rate-limit.otr.action=REJECT` | Reject `NewOrderSingle` and `OrderCancelReplaceRequest` with `OrdRejReason=0`, `Text="Rate limit exceeded: order-to-trade ratio <ratio>"` (as built). `OrderCancelRequest` is never rejected by OTR (risk-reducing). |

Default enforcement mode: `MONITOR`.

An OTR rejection is not a throttle rejection: it does not count towards disconnection (Rule RL-18), and on a session with the extension on it keeps the rejection above, not a `BusinessMessageReject` with a throttle reject reason.

### Rule OTR-3 — OTR Exemptions

The following are exempt from OTR enforcement:
- `OrderCancelRequest` — risk-reducing; should never be blocked
- Sessions marked as market makers in `ParticipantRegistry` (`role=MARKET_MAKER`) — market makers have structurally high OTR due to continuous quoting obligations

### Rule RL-9 — Rate Limit Metrics

The following metrics are exposed via the standard observability pipeline (Feature 010):

| Metric | Type | Description |
|--------|------|-------------|
| `rate-limit.session.rejected` | Counter (per session) | Messages rejected by the throttle, any cause |
| `rate-limit.session.dropped` | Counter (per session) | Messages dropped (Rule RL-13) |
| `rate-limit.session.queued` | Counter (per session) | Messages put in the queue |
| `rate-limit.session.queue.depth` | Gauge (per session) | Messages in the queue now |
| `rate-limit.session.queue.wait` | Timer (per session) | Time from queueing to release, for released messages |
| `rate-limit.session.queue.overflow` | Counter (per session) | Messages rejected because the queue was full, or because they were too large to queue |
| `rate-limit.session.queue.expired` | Counter (per session) | Queued messages rejected because they waited too long |
| `rate-limit.session.queue.discarded` | Counter (per session) | Queued messages discarded or rejected at logout or disconnect (Rule RL-17) |
| `rate-limit.session.disconnected` | Counter (per session) | Disconnections under Rule RL-18 |
| `rate-limit.session.utilization` | Gauge (per session) | Current bucket fill as percentage of capacity |
| `rate-limit.warning.sent` | Counter (per session) | Warning notifications sent |
| `rate-limit.otr.current` | Gauge (per session) | Current order-to-trade ratio |
| `rate-limit.otr.breach` | Counter (per session) | OTR threshold breaches |

`rate-limit.firm.rejected` is removed with Rule RL-4.

### Rule RL-10 — Interaction with Feature 004

Feature 027 supersedes Rule R-1 (message rate limit) in Feature 004. The bucket check stays at step 11 of Feature 004's validation order, but the implementation changes from a simple per-second counter to the weight-based token bucket defined here. The arrival-order rule (Rule RL-15) is decided earlier, when the message arrives and before it is translated, so that a message behind a queue waits there before any other check. A queued message is translated and validated again from step 0 when it is released (Rule RL-16).

Rule R-2 (maximum concurrent resting orders) in Feature 004 is unchanged and independent of rate limiting.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-RL-01 | Messages within session rate limit accepted | Unit |
| AC-RL-02 | Messages exceeding session rate limit rejected with correct Text | Unit + System |
| AC-RL-03 | Token bucket refills over time; previously rejected session can send again | Unit + System |
| AC-RL-04 | Burst up to capacity accepted; capacity+1 rejected | Unit |
| AC-RL-05 | NewOrderSingle with weight 1.0 consumes 1 token | Unit |
| AC-RL-06 | OrderCancelRequest with weight 0.5 consumes 0.5 tokens | Unit |
| AC-RL-07 | Message type with weight 0 does not consume tokens | Unit |
| AC-RL-08 | Custom weight configured per message type; correct number of tokens consumed | Unit |
| AC-RL-09 | Per-session override: session with custom capacity/refill uses those values, not global | Unit |
| AC-RL-10 | Removed with Rule RL-4 | — |
| AC-RL-11 | Removed with Rule RL-4 | — |
| AC-RL-12 | Removed with Rule RL-4 | — |
| AC-RL-13 | Removed with Rule RL-4 | — |
| AC-RL-14 | Removed with Rule RL-4 | — |
| AC-RL-15 | Rejected message does not consume tokens (Rule RL-7) | Unit |
| AC-RL-16 | Warning threshold configured: TradingSessionStatus sent when bucket drops below threshold | Unit |
| AC-RL-17 | Warning sent at most once per refill cycle; not repeated until bucket recovers | Unit |
| AC-RL-18 | No warning threshold configured: no TradingSessionStatus sent | Unit |
| AC-RL-19 | OTR monitor mode: ratio exceeds max, warning logged, metric incremented, message accepted | Unit |
| AC-RL-20 | OTR reject mode: NewOrderSingle rejected when ratio exceeds max | Unit |
| AC-RL-21 | OTR reject mode: OrderCancelRequest accepted even when ratio exceeds max (OTR-3) | Unit |
| AC-RL-22 | OTR reject mode: market maker session exempt from OTR enforcement (OTR-3) | Unit |
| AC-RL-23 | OTR with zero trades in window: ratio treated as infinite; breaches max-ratio | Unit |
| AC-RL-24 | OTR rolling window: messages outside window are excluded from count | Unit |
| AC-RL-25 | Session reconnect resets session bucket to full capacity | Integration |
| AC-RL-26 | Removed with Rule RL-4 | — |
| AC-RL-27 | Metrics: rate-limit.session.rejected incremented on rejection | Unit |
| AC-RL-28 | Metrics: rate-limit.otr.current reflects correct ratio | Unit |
| AC-RL-29 | Rate limiting disabled when no config present: all messages accepted | Unit |
| AC-RL-30 | Removed with Rule RL-4 | — |
| AC-RL-31 | `OrderCancelReplaceRequest` accepted by session layer: OTR order count incremented by 1, not 2; the prior order version does not contribute an additional cancel event | Unit |
| AC-RL-32 | IOC order accepted by session layer, expired by matching engine with no fill (`ExecType=Expired`): OTR order count incremented by 1; OTR trade count unchanged; OTR ratio increases correctly | Integration |
| AC-RL-33 | Session reconnect (`Logon` with same `participantId`): OTR rolling window preserved; order count and trade count from before reconnect remain in the window; ratio unchanged by the reconnect event | Integration |
| AC-RL-34 | Two concurrent sessions with the same `participantId` (`SenderCompID` A and B): orders from both sessions count against the same OTR rolling window; combined order count reflects messages from both sessions | Integration |
| AC-RL-35 | `OrderCancelRequest` with default config (cancel weight=0): does not consume session bucket tokens; accepted even when bucket is exhausted | Unit |
| AC-RL-36 | `QuoteCancel` with default config (cancel weight=0): does not consume session bucket tokens; accepted even when bucket is exhausted | Unit |
| AC-RL-37 | `OrderCancelRequest` with `market.rate-limit.weights.cancel=0.5`: consumes 0.5 tokens; rejected when bucket has fewer than 0.5 tokens | Unit |
| AC-RL-38 | `OrderMassCancelRequest` with default config (mass-cancel weight=0): consumes no tokens; accepted even when bucket is exhausted. With weight > 0 and an empty bucket: rejected with `OrderMassCancelReport`, `MassCancelResponse=0`, `MassCancelRejectReason=99`. `Quote`, `QuoteRequest`, and `QuoteResponse` with weight 1 and an empty bucket: rejected with `BusinessMessageReject` reason 4 (RL-1, RL-2, RL-6) | Unit |
| AC-RL-39 | `market.rate-limit.enabled=false`: a session sending far beyond any configured capacity has every message accepted; nothing is queued, dropped, or rejected by the throttle, and no warning or disconnection follows (RL-11) | Unit + System |
| AC-RL-40 | Venue enabled, one session's override `enabled: false`: that session is not throttled; another session is. Venue disabled, one session's override `enabled: true`: that session is throttled; another session is not (RL-3, RL-11) | Unit |
| AC-RL-41 | Per-session override of one field only (`capacity`): that session uses its capacity and every other field from the venue default (RL-3) | Unit |
| AC-RL-42 | Each override field (`enabled`, `capacity`, `refill-per-second`, `action`, `queue.*`, `disconnect.*`, `warning-threshold-pct`, `extension.*`) set on a session takes effect for that session only (RL-3) | Unit |
| AC-RL-43 | No `capacity` or `refill-per-second` configured anywhere: an enabled session gets capacity 100 and refill 50. An override outside a field's range: the venue refuses to start, naming the session and the field (RL-3) | Unit |
| AC-RL-44 | A configuration with any `market.rate-limit.firm.*` key: the venue refuses to start, naming the key, with `market.rate-limit.enabled` true and with it false (RL-4) | Unit |
| AC-RL-45 | Action `DROP`, bucket empty: the message gets no reply, never reaches the sequencer, is logged and counted in `rate-limit.session.dropped`; the session's next sequence number follows on without a gap (RL-13) | Unit + System |
| AC-RL-46 | Action `QUEUE`, bucket empty: the message is queued, released when tokens refill, deducts its weight on release, and is answered with the reply of its normal processing (RL-14, RL-16) | Unit + System |
| AC-RL-47 | Action `QUEUE`, queue at `max-messages`: the next over-limit message is rejected with `Text="Rate limit exceeded: session message rate, queue full"`. A message longer than 2,048 bytes that would be queued: rejected with `Text="Rate limit exceeded: session message rate, message too large to queue"` (RL-6, RL-14) | Unit |
| AC-RL-48 | Action `QUEUE`: a queued message older than `max-wait-millis` is removed and rejected with `Text="Rate limit exceeded: session message rate, queued message expired"`; it never reaches the sequencer (RL-14) | Unit |
| AC-RL-49 | Action `QUEUE`, an order queued, then a weight-0 `OrderCancelRequest` and an `OrderCancelReplaceRequest` for it arrive with tokens available: neither is answered as unknown; both join the queue behind the order, and the order is processed before them, then they in order (RL-15, RL-16) | Unit + System |
| AC-RL-50 | Action `QUEUE`, queue not empty, bucket holding tokens: an arriving weight-1 message is queued behind the others, not processed ahead of them (RL-15) | Unit |
| AC-RL-51 | A queued order released after a kill switch for its participant was engaged while it waited: rejected by the kill switch step, not forwarded. Two queued orders with the same `ClOrdID`: the second is rejected as a duplicate on release. A released order's audit record carries its arrival time as its time of receipt (RL-16) | Unit + System |
| AC-RL-52 | A queued order released and accepted: OTR order count incremented once, at release; a queued order that expires: not counted (OTR-1) | Unit |
| AC-RL-53 | Client logs out, or the connection drops, with messages queued: none reaches the sequencer, no reply is sent, `rate-limit.session.queue.discarded` counts them. The venue logs the session out with messages queued: each is rejected with the "discarded at logout" text, in order, before the `Logout` (RL-17) | Integration |
| AC-RL-54 | `disconnect.enabled=true`, `max-throttled=N`, `window-seconds=T`: N throttled messages within T keep the session connected; the (N+1)th gets its reject with `; session will be disconnected` in `Text`, then the queued messages their rejects, then `Logout` with the Rule RL-18 text, then disconnection (RL-18) | Unit + System |
| AC-RL-55 | Disconnection under action `DROP`: the message that passes the limit receives a reject, not silence (RL-18) | Unit |
| AC-RL-56 | Throttled messages spread so that no window of T seconds holds more than N: no disconnection (RL-18) | Unit |
| AC-RL-57 | Queued-then-released messages do not count towards the disconnection limit (RL-18) | Unit |
| AC-RL-58 | Disconnection: cancel-on-disconnect (Feature 008) cancels the session's resting orders; the session can log on again at once with an empty breach count (RL-18) | Integration |
| AC-RL-59 | `disconnect.enabled=false`: a session throttled without limit is never disconnected for its rate (RL-18) | Unit |
| AC-RL-60 | Runtime change of the venue `capacity`: an active session with no override uses the new value on its next message, keeping its tokens capped at the new capacity; an active session with a `capacity` override does not change, and neither its bucket nor its OTR window is touched. Runtime change of the venue `queue.max-wait-millis` or `disconnect.max-throttled`: no session's bucket is refilled and no OTR window is cleared (RL-19) | Unit + System |
| AC-RL-61 | Runtime change of a session's override, then setting it to "inherit": the session uses the override, then the venue default; RESET restores the boot value. A value outside a field's range is refused (RL-19) | Unit + System |
| AC-RL-62 | Runtime change of `action` from `QUEUE` to `REJECT` with messages queued: queued messages are still released or expire; later over-limit arrivals are rejected (RL-19) | Unit |
| AC-RL-63 | Runtime switch-off with messages queued, some of them past `max-wait-millis`: all are released at once, in order, through Rule RL-16's processing, without token deduction; none is rejected as expired. An `OrderCancelRequest` for a queued order that arrives after the switch-off and before the next duty cycle: the order is released first, and the cancel is not answered as unknown (RL-15, RL-19) | Unit |
| AC-RL-64 | Venue booted with `market.rate-limit.enabled=false`, then switched on at runtime: each active session is throttled from its next message, starting with a full bucket and an empty breach count (RL-11, RL-19) | Unit + System |
| AC-RL-65 | Runtime lowering of `queue.max-messages` below a queue's length: no queued message is removed; arrivals are rejected as queue full until the queue is shorter than the bound (RL-19) | Unit |
| AC-RL-66 | `extension.*` and the weights are not runtime-adjustable: an attempt to change them through Feature 039 is refused (RL-19) | Unit |
| AC-RL-67 | Extension enabled, FIX 4.4 session: responses are those of Rules RL-6 and RL-8, no extension field is sent, and `ThrottleInst` is not read (TX-1) | Unit + System |
| AC-RL-68 | Extension enabled, FIX 5.0 SP2 session, `notify-on-logon=true`: a `UserNotification` with `UserStatus=1`, the Rule TX-4 group and `Text` follows the Logon response (TX-2, TX-4) | Unit + System |
| AC-RL-69 | Extension enabled, FIX 5.0 SP2 session, `notify-on-logon=false`: no `UserNotification` at logon; a `UserRequest` with `UserRequestType` 4 or 5 and the session's own `Username` gets a `UserResponse` echoing `UserRequestID` and `Username`, with `UserStatus=1`, the Rule TX-4 group, and the free text in `UserStatusText`; a runtime change of the session's limits sends a `UserNotification` with `UserStatus=9` and the new group; switching the session's throttle off sends one with `UserStatus=9`, no `ThrottleParamsGrp`, and `Text` saying no throttle applies (TX-2, TX-3, TX-4, RL-19) | Unit + System |
| AC-RL-70 | `UserRequest` for another `Username`: `UserResponse` with `UserStatus=3` and no limits; `UserRequest` of another type: `UserResponse` with `UserStatus=6` and `UserStatusText="Unsupported UserRequestType"`; a `UserRequest` consumes no tokens (TX-3) | Unit |
| AC-RL-71 | Throttle group contents for each action: `REJECT` and `DROP` give `ThrottleAction=2`, `QUEUE` gives `0`; `ThrottleNoMsgs` is the refill rate over one second; `ThrottleMsgTypeGrp` lists exactly the types with weight > 0; under `DROP` the free text states that messages are discarded without reply (TX-4) | Unit |
| AC-RL-72 | Session action `DROP`, an order with `ThrottleInst=1`: the order is queued, not dropped; session action `QUEUE`, an order with `ThrottleInst=0`: the order is rejected (TX-5) | Unit |
| AC-RL-73 | Extension session: an `ExecutionReport` for a released order carries `ThrottleStatus=1`, and `ThrottleInst` echoed when sent; an `ExecutionReport` for an order never queued carries no `ThrottleResponse` (TX-6) | Unit |
| AC-RL-74 | Extension session, for a `NewOrderSingle`, an `OrderCancelReplaceRequest`, and a `Quote`: a throttled message gets `BusinessMessageReject` with reason 8, `RefMsgType` and `BusinessRejectRefID` set, and no `ExecutionReport` or `OrderCancelReject`; an order rejected because of its `ThrottleInst=0` gets reason 10; an order queued by `ThrottleInst=1` that expires gets reason 8 (TX-6) | Unit |
| AC-RL-75 | Extension session: the message that triggers a disconnection gets `BusinessMessageReject` with reason 9, then `Logout` (TX-6, RL-18) | Unit + System |
| AC-RL-76 | Extension session with a warning threshold: the warning is a `UserNotification` with `UserStatus=6` and `ThrottleAction=4`, and no `TradingSessionStatus` is sent (TX-7) | Unit |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.rate-limit.enabled` | boolean | `false` | Master switch for the message-rate throttle (RL-11); runtime-adjustable |
| `market.rate-limit.session.capacity` | integer >= 1 | `100` | Maximum tokens per session bucket |
| `market.rate-limit.session.refill-per-second` | integer >= 1 | `50` | Token refill rate per second |
| `market.rate-limit.session.action` | `REJECT`, `DROP`, `QUEUE` | `REJECT` | What happens to an over-limit message (RL-12) |
| `market.rate-limit.session.queue.max-messages` | integer >= 1 | `100` | Queue length bound (RL-14) |
| `market.rate-limit.session.queue.max-wait-millis` | integer >= 1 | `1000` | Longest a message may wait in the queue (RL-14) |
| `market.rate-limit.session.disconnect.enabled` | boolean | `false` | Disconnect on sustained breach (RL-18) |
| `market.rate-limit.session.disconnect.max-throttled` | integer >= 1 | `100` | Throttled messages allowed in the window (RL-18) |
| `market.rate-limit.session.disconnect.window-seconds` | integer >= 1 | `10` | Rolling window for the disconnection count (RL-18) |
| `market.rate-limit.session.extension.enabled` | boolean | `false` | FIX throttle extension on FIX 5.0 SP2 sessions (TX-1) |
| `market.rate-limit.session.extension.notify-on-logon` | boolean | `true` | Send the limits in a `UserNotification` after logon (TX-2) |
| `market.rate-limit.weights.new-order` | decimal >= 0 | `1.0` | Weight for NewOrderSingle |
| `market.rate-limit.weights.cancel` | decimal >= 0 | `0` | Weight for OrderCancelRequest (default 0 = exempt; cancels are risk-reducing). Changed from `1.0` (RL-2) |
| `market.rate-limit.weights.cancel-replace` | decimal >= 0 | `1.0` | Weight for OrderCancelReplaceRequest |
| `market.rate-limit.weights.mass-cancel` | decimal >= 0 | `0` | Weight for OrderMassCancelRequest (default 0 = exempt; cancels are risk-reducing). New |
| `market.rate-limit.weights.quote-request` | decimal >= 0 | `1.0` | Weight for QuoteRequest |
| `market.rate-limit.weights.quote` | decimal >= 0 | `1.0` | Weight for Quote |
| `market.rate-limit.weights.quote-response` | decimal >= 0 | `1.0` | Weight for QuoteResponse |
| `market.rate-limit.weights.quote-cancel` | decimal >= 0 | `0` | Weight for QuoteCancel (default 0 = exempt; cancels are risk-reducing). Changed from `1.0` (RL-2) |
| `market.rate-limit.warning-threshold-pct` | decimal, 0 or greater than 0 and less than 100 | `0` (no warning) | Warning when bucket falls below this % (RL-8) |
| `market.rate-limit.otr.window-seconds` | integer | `60`; 0 or less means 60 | Rolling window for OTR calculation |
| `market.rate-limit.otr.max-ratio` | decimal >= 0 | none (disabled) | Maximum permitted order-to-trade ratio |
| `market.rate-limit.otr.action` | `MONITOR`, `REJECT` | `MONITOR` | Action when OTR is exceeded |
| `market.sessions.list[].rate-limit.*`, `market.firms[].sessions[].rate-limit.*` | as the venue keys above | inherit | Per-session overrides (RL-3) |

The `market.rate-limit.firm.*` keys (`enabled`, `capacity`, `refill-per-second`, `allow-lazy-buckets`) are removed and refused at boot (RL-4).

## Edge Cases

- Session has the throttle off (venue switch off, or its override off): all messages pass; nothing is queued, dropped, or rejected by the throttle.
- No capacity or refill rate configured: the defaults, 100 and 50, apply (RL-3).
- Message weight is 0 for a message type: it consumes no tokens and is never over the limit while the queue is empty; while the queue is not empty it joins the queue (RL-15).
- Token bucket underflows (fractional tokens after weight deduction): Bucket tracks tokens as a `double`; message accepted if `remaining >= weight` before deduction.
- Burst: rapid messages within one second: Allowed up to bucket capacity; subsequent messages are over the limit until refill.
- Session reconnect (new Logon): session bucket resets to full capacity, the queue starts empty, and the breach count starts empty. OTR rolling window is **not** reset — it is keyed on `participantId` and persists across reconnects (see Rule OTR-1).
- A message with a weight greater than the bucket's capacity: it can never be accepted. Under `REJECT` and `DROP` it is rejected or dropped every time; under `QUEUE` it reaches the head of the queue and waits until it expires, and the messages behind it expire too. Configuring a weight above a session's capacity is an operator error; the venue logs a WARN at boot, and at a runtime change, for each session whose capacity is below the largest weight.
- Queued message whose instrument is halted, or whose participant is killed or suspended, while it waits: rejected by that check when released (RL-16).
- Cancel or replace of a queued order: joins the queue behind the order, and is processed after it (RL-15).
- Queued cancel whose order was filled while both waited: the cancel is processed after the order, so it is answered as a cancel of a filled order.
- A message longer than a queue slot that would be queued: rejected as too large to queue (RL-14).
- Session logs out while messages are queued: discarded without reply when the client logs out or the connection drops; rejected before the `Logout` when the venue logs the session out (RL-17).
- Session layer fails with messages queued: they are lost and never answered (RL-17).
- `DROP` and the disconnection count: dropped messages count; the message that passes the limit gets a reject instead of silence (RL-18).
- `ThrottleInst` on a FIX 4.4 session: not a field of that dialect; it is not read (TX-5).
- `ThrottleInst` on a `Quote`: not read (TX-5).
- Runtime change while a queue is non-empty: see Rule RL-19.
- OTR ratio with zero trades in window: Ratio treated as infinite; breaches `max-ratio` if configured.
- OTR window straddles market close/open: Window slides naturally; counters reflect only messages within the window regardless of market state transitions.
- Cancel/replace accepted: OTR order count incremented by 1 (not 2); the replacement is a single modification event (Rule OTR-1).
- IOC expires with no fill: OTR order count +1, trade count unchanged; ratio inflates correctly (Rule OTR-1).
- OTR REJECT mode and OrderCancelRequest: Cancel never rejected by OTR (Rule OTR-3).
- Market maker session and OTR: Exempt from OTR enforcement (Rule OTR-3).
- Rate-limited message that would also fail other pre-trade checks, with the queue empty: the bucket check is at step 11 (Feature 004 validation order); earlier checks (instrument state, participant suspension, etc.) fire first. With messages queued, the message joins the queue first, and its checks run on release (RL-15, RL-16).

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Supersedes Rule R-1; the bucket check remains at validation step 11; released messages are validated again from step 0 |
| [008 — Cancel on Disconnect](../008-cancel-on-disconnect/requirements.md) | Applies to resting orders when Rule RL-18 disconnects a session; queued messages are not resting orders |
| [010 — Observability](../010-observability/requirements.md) | Metrics exposed via standard observability pipeline |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch blocking supersedes rate limiting (checked at step 0 before step 11), including for released messages |
| [028 — Order Audit Trail](../028-order-audit-trail/requirements.md) | A released message's time of receipt is its arrival (RL-16) |
| [039 — Runtime Configuration Reconfiguration](../039-runtime-config-reconfig/requirements.md) | Runtime adjustment of the master switch, the venue defaults, and the per-session overrides (RL-19) |
| [040 — Pluggable Order-Entry FIX Dialects](../040-pluggable-order-entry-fix-dialects/requirements.md) | The throttle extension needs the FIX 5.0 SP2 dialect (T-0182) and its capabilities (TX-8, Feature 040 Rule CAP-3) |
