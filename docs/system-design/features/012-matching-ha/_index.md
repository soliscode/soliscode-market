# docs/features/012-matching-ha/

Matching layer high availability: warm-standby tailing, etcd lease arbitration, planned handoff, unplanned failover, and TRIGGERED_PENDING stop promotion.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules MHA-01..MHA-15 (warm standby, lease acquisition, planned handoff, unplanned failover, split-brain prevention, TRIGGERED_PENDING stop promotion); 15 acceptance criteria |
| [design.md](design.md) | Scope; derivation notes; warm-standby protocol; lease lifecycle; planned handoff and unplanned failover sequence; split-brain prevention via fencing token; standby replay failure handling |
