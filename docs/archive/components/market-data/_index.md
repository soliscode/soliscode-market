# docs/components/market-data/

Configurable-depth market data broadcast (`market-marketdata` module). Subscribes to `BookChanged` events and publishes FIX `MarketDataSnapshotFullRefresh` to registered clients.

| File | Contents |
|------|----------|
| [overview.md](overview.md) | Responsibilities, 7-component breakdown (BookChangeConsumer, BookChangedLogTransport, DepthCache, MarketDataAcceptor, SubscriptionRegistry, SnapshotPublisher, MarketDataLeaseHolder) |
