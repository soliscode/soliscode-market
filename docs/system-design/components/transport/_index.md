# docs/components/transport/

Pluggable transport and codec implementations (`market-transport` module). Selected at startup by topology; session and matching layers only see the interfaces from `market-api`.

| File | Contents |
|------|----------|
| [overview.md](overview.md) | Responsibilities, 6-component breakdown (InProcessTransport, SocketTransport, HighPerfTransport, SbeCodec, TextCodec, DurableTransport) |
| [api-contract.md](api-contract.md) | `Transport<C,E>` interface pseudocode, `Codec<C,E>` interface pseudocode, `DurableTransport` contract and lifecycle |
