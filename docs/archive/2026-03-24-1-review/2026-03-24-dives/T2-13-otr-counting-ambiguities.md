# T2-13 Dive: Pre-Trade OTR Counting Ambiguities (Cancel/Replace, IOC Zero-Fill, Session Reconnect)

**Review date:** 2026-03-24
**Tag:** T2-13
**Reviewers:** Pre-Trade (conditions 3, 4)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

Feature 027 Rule OTR-1 defines the Order-to-Trade Ratio monitor, but leaves three counting edge cases undocumented: (1) whether an `OrderCancelReplaceRequest` counts as one or two OTR order events, (2) whether a zero-fill IOC inflates the ratio by incrementing the order count without a corresponding trade, and (3) whether the OTR rolling window resets on session reconnect. Each case has a different correct answer with a regulatory basis in MiFID II RTS 6 Article 17. An implementor reading only OTR-1 today has no guidance on any of them.

---

## Detailed Explanation

### The three gaps in Rule OTR-1

Rule OTR-1 defines:
> "Order count: number of `NewOrderSingle`, `OrderCancelRequest`, and `OrderCancelReplaceRequest` messages accepted (not rejected) within the window."
> "Trade count: number of fill events (`ExecType=Fill` or `ExecType=PartialFill`) received for the session within the window."

**Gap 1 — Cancel/replace event count:** `OrderCancelReplaceRequest` appears in the order count list as a single item. A cancel/replace is a single FIX message, but it atomically cancels the prior order version and creates a new one. An implementor who models cancel/replace as "cancel + new order" would count it as 2 order events, doubling its OTR contribution. An implementor who reads Rule OTR-1 literally counts it as 1. The rule does not say which is correct.

**Gap 2 — Zero-fill IOC:** An IOC order that the matching engine cannot fill immediately is expired with `ExecType=Expired` / `OrdStatus=Expired`. No fill event is produced. Rule OTR-1 counts "fill events (`ExecType=Fill` or `ExecType=PartialFill`)" — an expired IOC produces neither. The order was accepted by the session layer (it passed all pre-trade checks), so it increments the order count by 1. It contributes 0 to the trade count. For a participant submitting large numbers of marketable IOC orders that miss, this inflates the OTR.

The design is silent on whether this is intentional. Two interpretations exist:
- *Intentional (correct):* Zero-fill IOC counts as a submitted order with no resulting trade. This is the correct behavior — the participant submitted an order, it just did not trade. The inflated ratio signals aggressive order activity.
- *Unintentional (wrong):* Zero-fill IOC should be excluded because it reflects venue liquidity rather than participant behavior. Some venues make this distinction; MiFID II does not.

The rule should state which interpretation applies so that the implementation is unambiguous.

**Gap 3 — OTR window on session reconnect:** Rule OTR-1 says the monitor tracks "per session" — this is ambiguous. If "session" means `SenderCompID` (FIX session identity), then a reconnect (new `Logon`) creates a new monitor with an empty window, resetting the OTR. If "session" means `participantId` (participant identity, which persists across reconnects), the window is preserved. Feature 027 edge cases address the token bucket (AC-RL-25: session reconnect resets session bucket to full capacity) but say nothing about the OTR window.

A participant who knows their OTR is approaching the enforcement threshold could disconnect and reconnect to reset the window — regulatory arbitrage. MiFID II RTS 6 measures OTR at the participant level, not the connection level.

Additionally, Rule OTR-1 does not address what happens when `ResetSeqNumFlag=Y` is set on reconnect (a full sequence reset). This should not affect OTR because OTR is a risk metric, not a sequencing artifact.

### Why all three need derivation notes

Rule OTR-1 is the authoritative specification for OTR behavior. Derivation notes address design choices that are not self-evident from the rule text. All three gaps are non-obvious. An implementor could reasonably choose either interpretation for each, producing implementations with different compliance characteristics.

---

## How Similar Systems Handle It

### LSE / LSEG (MillenniumIT)

Cancel/replace counts as one order modification event in the OTR numerator. Zero-fill IOC orders (immediate kills with no fill) are counted as submitted orders; they increment the order numerator. The OTR window is per-participant (Member ID), not per FIX session or connection; reconnecting does not reset the window. LSEG's MiFID II compliance documentation explicitly states: "The OTR is measured over a rolling period per firm; session disconnections do not affect the measurement window."

### Euronext

Euronext applies MiFID II RTS 6 per-member OTR monitoring. Order modifications (including cancel/replace) count as single modification events. Zero-fill orders (whether IOC with no fill or orders cancelled before execution) count toward the order numerator. The OTR counter is persistent across session reconnects within the same business day.

### Deutsche Börse (XETA / T7)

T7's OTR monitoring is per-Business Unit. Cancel/replace (modify) is a single "modification" order event. IOC orders with no fill are counted as submitted orders since the participant chose to submit them. The OTR window does not reset on session logout/logon; it persists for the business day window.

### CME Globex

CME's mass quote / order activity monitoring: cancel/replace is one message in the order count. IOC with no fill counts as an order. The monitoring window is per-firm, not per-session; reconnects do not reset.

### General MiFID II / RTS 6 principle

RTS 6 Article 17 defines the OTR numerator as "the total number of orders submitted, including order modifications and cancellations." The denominator is "the total number of transactions concluded." Key regulatory conclusions:
1. An `OrderCancelReplaceRequest` is a single "order modification" — it counts as 1 in the numerator.
2. A zero-fill IOC is a submitted order that did not transact — it counts in the numerator but not the denominator. The ratio rightly increases because the participant submitted an order that consumed exchange capacity without producing a trade.
3. OTR is measured per investment firm (participant), not per connection. Session reconnects within the business day do not reset the window.

---

## Recommendation

### Three derivation notes to add to Feature 027 Rule OTR-1

**Note 1 — Cancel/replace counts as 1 order event:**

Add to Rule OTR-1 after the order count definition:

> **Cancel/replace event count:** An `OrderCancelReplaceRequest` counts as **1 order event** in the OTR numerator — not 2. Although a cancel/replace atomically cancels the prior order version and creates a new one, it is a single message and a single "order modification" in the sense of MiFID II RTS 6 Article 17 ("orders submitted, including order modifications and cancellations"). This is consistent with how every major EU-regulated venue counts modifications.

**Note 2 — Zero-fill IOC counts as 1 order event with 0 trade contribution:**

Add to Rule OTR-1 after the trade count definition:

> **Zero-fill IOC:** An IOC order that reaches the matching layer and is expired without any fill (`ExecType=Expired`) is an accepted order (it passed all pre-trade checks). It increments the OTR order count by 1. It produces no fill event, so the trade count is not incremented. The OTR ratio increases. This is intentional and correct under MiFID II RTS 6: the participant submitted an order that consumed exchange resources without producing a trade. The inflated ratio reflects legitimate OTR pressure from aggressive marketable-IOC activity.

**Note 3 — OTR window is per-participantId; reconnect does not reset it:**

The current rule says "per session" — this must be changed to "per participant." Add:

> **OTR monitor scope — per participantId, not per SenderCompID:** `OrderToTradeMonitor` maintains one rolling window per `participantId` (the stable participant identity from `ParticipantRegistry`), not per `SenderCompID` (FIX session identity). A participant may have multiple concurrent sessions; all count against the same rolling window. A session reconnect (new `Logon`, with or without `ResetSeqNumFlag=Y`) does **not** reset the OTR window. The window advances purely by elapsed time (`market.rate-limit.otr.window-seconds`). This is required for MiFID II compliance: resetting the window on reconnect would allow a participant to game OTR enforcement by disconnecting when approaching the threshold.

### New acceptance criteria

**AC-RL-31:** `OrderCancelReplaceRequest` that is accepted increments OTR order count by 1, not 2; the order that was modified does not contribute an additional cancel event to the count.

**AC-RL-32:** IOC order accepted by session layer but expired by matching engine with no fill: OTR order count incremented by 1; OTR trade count not incremented; OTR ratio increases correctly.

**AC-RL-33:** Session reconnect (`Logon` with same `participantId`): OTR rolling window is preserved; order count and trade count from before reconnect are still visible in the window; OTR ratio is unchanged by the reconnect event.

**AC-RL-34:** Participant with two concurrent sessions (`SenderCompID` A and B, same `participantId`): orders from both sessions count against the same OTR rolling window.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` (Feature 027) | Rule OTR-1, after order count definition | Add cancel/replace = 1 event derivation note |
| `requirements.md` (Feature 027) | Rule OTR-1, after trade count definition | Add zero-fill IOC derivation note |
| `requirements.md` (Feature 027) | Rule OTR-1, "per session" phrase | Change to "per participantId"; add reconnect-does-not-reset note |
| `requirements.md` (Feature 027) | Acceptance Criteria | Add AC-RL-31 through AC-RL-34 |
