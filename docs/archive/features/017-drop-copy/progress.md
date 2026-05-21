# Feature 017 — Drop Copy: Progress

## Status: Design Complete

| Phase | Description | Status |
|-------|-------------|--------|
| 1 | Configuration and Session Type Infrastructure | Not started |
| 2 | DropCopyAcceptor | Not started |
| 3 | DropCopyDispatcher | Not started |
| 4 | Integration with ExecutionReportBuilder | Not started |
| 5 | Spring Wiring and Startup | Not started |
| 6 | Metrics | Not started |
| 7 | Metrics | Not started |
| 8 | Integration Tests | Not started |

## Notes

- Design documents authored 2026-03-07
- Revised to use `TradeCaptureReport` (MsgType=AE) instead of ExecutionReport copies — fills only, both sides per message
- No code dependencies on unfinished features; can proceed independently once Feature 005 (FIX Session) is implemented
- RFQ drop copy is explicitly out of scope for v1; can be added later by extending `TradeCaptureReportBuilder`
- `TradeCaptureReport` format added to `docs/system/api-contracts.md` §7.1
