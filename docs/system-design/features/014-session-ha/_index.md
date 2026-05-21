# docs/features/014-session-ha/

Session layer high availability: fast crash recovery via OrderContextStore log replay and event-log catch-up; quiescence-gated rolling update with minimal in-flight activity at restart.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules SSL-01..SSL-16 (OrderContextStore replay, event-log catch-up, QFJ session state reload, fill-gap recovery via ResendRequest, quiescence monitor, graceful planned shutdown, reference price persistence on shutdown); 16 acceptance criteria |
| [design.md](design.md) | Scope; derivation notes; crash recovery sequence; quiescence-gated planned shutdown; QuiescenceMonitor blocking conditions; reference price store lifecycle; data flow diagram |
