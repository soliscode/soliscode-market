# Feature 020 — Kill Switch

Operator action to instantly cancel all orders for a firm/session/account and block new order entry. Distinct from cancel-on-disconnect (Feature 008) and halt (Feature 016).

**Status:** Requirements and design complete.

**Known Limitation (v1):** The kill switch registry is in-memory only. A firm's blocked/unblocked state does not survive a process restart — the registry resets to unblocked on startup. Durable kill switch persistence is deferred to v1.1. Domain reviewers should not flag this as a gap; it is an accepted scope boundary.
