# docs/features/006-market-data/

Configurable-depth market data subscription and snapshot broadcast over FIX.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules D-01..D-20: subscription via MarketDataRequest, snapshot-on-subscribe, real-time `BookChanged`-triggered updates, configurable depth, time-series sink, session rate limits, subscription limits; 57 ACs (AC-MD-01..57). Note: `BookChanged` buffers list bid and ask entries in non-interleaved groups — all bids first (best bid first, descending price), then all asks (best ask first, ascending price). `ORDER_COUNT` per-level counts follow the same non-interleaved grouping (all bid order counts, then all ask order counts). |
| [design.md](design.md) | Buffer pool ownership protocol; DepthCache update logic; subscription lifecycle; serialize-once snapshot encoding; I/O thread pool fan-out; subscriber coalescing; field group composition; relay topology; time-series sink design |
