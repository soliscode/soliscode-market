# docs/components/rfq/

RFQ engine (`market-rfq` module). Manages multi-dealer and single-dealer quote-collection workflows, quote ranking, anonymization, and trade execution. Communicates with the session layer via `Transport<RfqCommand, RfqEvent>`.

| File | Contents |
|------|----------|
| [overview.md](overview.md) | Responsibilities, 11-component breakdown, 3 pluggable strategy interfaces, threading model, hot-path constraints |
