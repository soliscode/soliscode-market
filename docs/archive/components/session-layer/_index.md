# docs/components/session-layer/

FIX 4.4 order-entry gateway (`market-session` module). Translates FIX messages to `MatchingCommand`, enforces pre-trade validation, and manages per-session order context.

| File | Contents |
|------|----------|
| [overview.md](overview.md) | Responsibilities, full 15-component breakdown table (MarketAcceptor, SessionHandler, FIXTranslator, PreTradeValidator, OrderContextStore, SessionDispatcher, etc.) |
| [domain-model.md](domain-model.md) | Order identity fields, `OrderContext` record fields, fill tracking fields, `OrderContextStore` indexing strategy |
