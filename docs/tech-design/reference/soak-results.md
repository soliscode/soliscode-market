# Soak results

T-0272. Every soak run of a release (`scripts/release/soak-suite.sh`), newest first: one row per soak
test. Written by `scripts/release/soak-log.sh` from the run records; each release commit carries it as
it stands. A full-length run in which every test passed is what `scripts/release/release.sh --public`
needs. See [build-and-test.md](build-and-test.md), "Soak tests". Length is `short`, `full`, or
`partial` for a run stopped early by decision (it counts for no release).

| Started (UTC) | Release | Test | Length | Ran | Verdict | Result | Machine |
|---|---|---|---|---|---|---|---|
