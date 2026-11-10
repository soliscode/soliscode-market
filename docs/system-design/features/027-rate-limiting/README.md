# Feature 027 — Capacity Management / Rate Limiting

Message rate limiting per FIX session, with venue defaults and per-session overrides adjustable at runtime. An over-limit message is rejected, dropped, or queued, and a session that keeps breaching its limit can be disconnected. On FIX 5.0 SP2 sessions the FIX throttle extension can announce the limits and carry the throttle fields. Enforced in the session layer, beyond queue overflow rejection. Includes order-to-trade ratio monitoring.

**Status:** Built (T-0375), except the FIX 5.0 SP2 throttle extension (TX-1 to TX-8, #376, which depends on T-0182) and the order-to-trade ratio gaps of OTR-1 and OTR-3 (#377). Revised 2026-10-17: the firm bucket is removed. See [requirements.md](requirements.md), "What is built".
