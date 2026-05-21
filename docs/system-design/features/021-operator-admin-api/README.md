# Feature 021 — Operator Admin API

Dedicated admin process (`market-admin`) exposing both FIX 4.4 admin sessions and REST endpoints for operator commands: halt, resume, kill switch, circuit breaker override, instrument state transitions, and system monitoring. Communicates with market processes via dedicated `AdminTransport` (direct calls in Topology A, TCP socket in Topology B/C). State-changing commands flow through the sequencer for ordering guarantees. CLI tool planned for future version.

**Status:** Requirements and design complete.
