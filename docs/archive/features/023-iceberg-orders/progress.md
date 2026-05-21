# Feature 023 — Iceberg / Hidden Orders: Progress

## Status: Design Complete

| Phase | Description | Status |
|-------|-------------|--------|
| 1 | Domain Model and Wire Format | Not started |
| 2 | Session Layer: Validation and FIX Translation | Not started |
| 3 | Matching Engine: SAME_PRIORITY Mode | Not started |
| 4 | Matching Engine: DISPLAY_FIRST Mode | Not started |
| 5 | Cancel/Replace for Iceberg Orders | Not started |
| 6 | Stop-Limit Iceberg | Not started |
| 7 | Configuration and Wiring | Not started |
| 8 | Persistence and Recovery | Not started |
| 9 | Integration Tests | Not started |

## Notes

- Design documents authored 2026-03-08
- MatchingCommand grows from 48 to 56 bytes (new `displayQty` field)
- `BookChanged` aggregation requires no code change — `OrderEntry.quantity` already represents displayed clip
- Depends on Feature 001 (CLOB Matching), Feature 005 (FIX Session), Feature 007 (Stop Order Trigger)
