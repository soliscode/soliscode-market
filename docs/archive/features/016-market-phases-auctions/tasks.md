# Feature 016 — Market Phases and Auctions: Tasks

> Tasks will be broken down during implementation planning.

---

## Task List

| # | Task | Status | Notes |
|---|------|--------|-------|
| 1 | Add new TradingState enum values (OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, POST_CLOSE) to domain model | Not Started | |
| 2 | Extend InstrumentStateStore with new states and auction sub-phase tracking | Not Started | |
| 3 | Implement AuctionStrategy interface in market-api | Not Started | |
| 4 | Implement MaxVolumeAuctionStrategy | Not Started | |
| 5 | Implement MaxVolumeMidpointAuctionStrategy | Not Started | |
| 6 | Implement AuctionManager in market-matching | Not Started | |
| 7 | Extend TradingScheduler with full daily lifecycle transitions | Not Started | |
| 8 | Implement CircuitBreakerMonitor | Not Started | |
| 9 | Implement PostCloseManager and ClosingPriceStore | Not Started | |
| 10 | Update PreTradeValidator (I-1, I-2) for new states | Not Started | |
| 11 | Implement INTRADAY_AUCTION collection timer and daily cap | Not Started | |
| 12 | Implement HALTED → INTRADAY_AUCTION resume path | Not Started | |
| 13 | Implement stop trigger on auction price | Not Started | |
| 14 | Publish auction prices and closing price to market data | Not Started | |
| 15 | Add configuration properties and validation | Not Started | |
| 16 | Unit tests: AC-MP-01..AC-MP-14 (PRE_OPEN, OPENING_AUCTION) | Not Started | |
| 17 | Unit tests: AC-MP-15..AC-MP-22 (INTRADAY_AUCTION, circuit breaker) | Not Started | |
| 18 | Unit tests: AC-MP-23..AC-MP-32 (PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE) | Not Started | |
| 19 | Integration tests: AC-MP-33..AC-MP-42 (HALTED resume, full lifecycle) | Not Started | |
