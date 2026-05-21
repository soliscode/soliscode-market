# docs/components/matching-layer/

CLOB matching engine (`market-matching` module). Single-threaded per instrument; owns order books, stop lists, and order lifecycle.

| File | Contents |
|------|----------|
| [overview.md](overview.md) | Responsibilities, hot-path invariants, full 12-component breakdown table (InstrumentProcessor, OrderManager, ClobMatchingEngine, StopList, etc.) |
| [domain-model.md](domain-model.md) | Order state (matching-layer view), `OrderEntry` record fields, order book structure (TreeMap notation), stop list structure, command sequence numbers, snapshot format |
