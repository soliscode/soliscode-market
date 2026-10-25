---
name: fix-protocol
description: FIX 4.4 / FIXT.1.1 specification reference — message structures, tag numbers, field types and enumeration values. Use when implementing, reviewing or debugging code that reads or writes FIX messages (order entry, market data, RFQ/quotes, drop copy, session-level messages), or when checking what a FIX tag or enum value means.
---

# FIX protocol reference

The files in `references/` are general FIX specification material, not venue-specific design. Read only the one the question needs:

| File | Contents |
|------|----------|
| `references/version-overview.md` | FIX 4.4, 5.0 and FIXT.1.1: what changed between them |
| `references/session-layer.md` | Logon, Logout, Heartbeat, TestRequest, Reject, SequenceReset, ResendRequest |
| `references/order-management.md` | NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, ExecutionReport, OrderCancelReject |
| `references/market-data.md` | MarketDataRequest, snapshot, incremental refresh, MarketDataRequestReject |
| `references/rfq-quotes.md` | QuoteRequest, Quote, QuoteResponse, QuoteStatusReport, QuoteCancel |
| `references/trade-reporting.md` | TradeCaptureReport, allocations, confirmations |
| `references/fields.md` | Tag index: number, type, versions, usage notes |
| `references/enumerations.md` | Enumeration values: OrdStatus, ExecType, OrdType, Side, TimeInForce, reject reasons, … |

## What the venue does (authoritative sources)

The venue's own FIX behaviour is defined in the design docs, not here:

- Supported messages, field tables, reject codes: `docs/system-design/system/api-contracts.md`, `docs/tech-design/reference/reject-code-mapping.md`
- FIX engine (Artio): ADR 032, `docs/system-design/system/decisions/032-artio-migration.md`
- Order-entry dialects: feature 040, `docs/system-design/features/040-pluggable-order-entry-fix-dialects/`
- Market data over FIXT.1.1 negotiation: feature 038, `docs/system-design/features/038-fix-market-data-plugins/`

When the spec and a design doc disagree, the design doc describes the venue. Say which one you followed.
