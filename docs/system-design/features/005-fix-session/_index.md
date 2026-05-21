# docs/features/005-fix-session/

FIX 4.4 session management: logon/logout, heartbeat, sequence numbering, and order-entry message handling.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Session requirements S-01..S-05 (logon, logout, heartbeat, cancel-on-disconnect, session allowlist), FIX message requirements F-01..F-05 and F-12 (NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, ExecutionReport, OrderCancelReject, MarketDataRequest), error requirements E-01..E-03; 26 ACs (AC-FS-01..26) |
| [design.md](design.md) | QuickFIX/J configuration; logon gating; HeartBtInt and sequence reset policies; double-logon collision handling; inbound message routing; orderId assignment; cross-port rejection; outbound ExecutionReport construction; FIX message store for gap-fill |
