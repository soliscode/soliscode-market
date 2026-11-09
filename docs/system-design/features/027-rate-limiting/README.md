# Feature 027 — Capacity Management / Rate Limiting

Message rate limiting per FIX session, with venue defaults and per-session overrides adjustable at runtime. An over-limit message is rejected, dropped, or queued, and a session that keeps breaching its limit can be disconnected. On FIX 5.0 SP2 sessions the FIX throttle extension can announce the limits and carry the throttle fields. Enforced in the session layer, beyond queue overflow rejection. Includes order-to-trade ratio monitoring.

**Status:** Requirements and design complete. Revised 2026-10-17: the firm bucket is removed, and the throttle action, queue, disconnection, per-session overrides, and throttle extension are designed, not built. The extension depends on T-0182. See [requirements.md](requirements.md), "Revision 2026-10-17".
