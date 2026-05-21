# Feature 029 — End-of-Day Processing

Position calculation, settlement file generation, and clearing submission.

## Trigger Modes

| Mode | Trigger | Trading Impact |
|------|---------|----------------|
| **Scheduled close** | `POST_CLOSE -> CLOSED` transition (Feature 016) | Trading stops, then EOD runs |
| **Administrative cut** | Configured time fires while instrument remains in `CONTINUOUS` | Trading continues, EOD runs against a point-in-time snapshot |

For 24/7 markets (crypto, forex), there is no natural close. An arbitrary configured time serves as the business day boundary. The EOD processor picks a sequencer log position as the cut point and computes positions from the event log up to that point, while the matching engine continues processing subsequent commands.

## Settlement Modes

| Mode | Description |
|------|-------------|
| **EOD batch** | Settlement calculations run during end-of-day processing for all trades in the completed business day |
| **Continuous (rolling)** | Each trade carries its own settlement date (T+N from execution); settlement processing runs continuously, resolving trades as they mature |

Both modes must be supported. The settlement mode is a configuration choice, independent of the trigger mode.

## Out of Scope

- Continuous margining (real-time margin recalculation on every fill or at frequent intervals) — future version

**Status:** In scope, not yet designed.
