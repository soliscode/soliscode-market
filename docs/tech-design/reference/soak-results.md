# Soak results

T-0272. Every soak run of a release (`scripts/release/soak-suite.sh`), newest first: one row per soak
test. Written by `scripts/release/soak-log.sh` from the run records; each release commit carries it as
it stands. A full-length run in which every test passed is what `scripts/release/release.sh --public`
needs. See [build-and-test.md](build-and-test.md), "Soak tests". Length is `short`, `full`, or
`partial` for a run stopped early by decision (it counts for no release).

| Started (UTC) | Release | Test | Length | Ran | Verdict | Result | Machine |
|---|---|---|---|---|---|---|---|
| 2026-10-22 21:32 | 0.1.18 | HeapSoakIT | short | 0.1 h | fail | live heap 324 MB at the end (max 324), second-half slope 6.771 MB/min, 305415 orders, 122104 trades | Darwin x86_64, 12 CPUs |
| 2026-10-22 13:09 | 0.1.17 | HeapSoakIT | partial | 3.0 h | pass | live heap 343 MB at the end (325-361 MB after minute 10), second-half slope -0.036 MB/min, 10859796 orders, 4341810 trades; T-0271, stopped at 3 h by decision | Darwin x86_64, 12 CPUs |
