# docs/features/008-cancel-on-disconnect/

Cancel-on-disconnect: automatic cancellation of resting orders when a FIX session disconnects.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Requirements S-04 (session disconnect triggers cancel-all) and C-03 (cancel-on-disconnect configurable per session), architecture data flow context, open design questions (grace period, partial fill at disconnect, reconnect window) |
| [design.md](design.md) | Disconnect detection; CancelAll dispatch protocol; reconnect gating via PendingCancelAll registry; client state recovery via ResendRequest; market-close CancelAll race prevention; BookChanged coalescing during CancelAll |
