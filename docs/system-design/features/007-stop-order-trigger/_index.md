# docs/features/007-stop-order-trigger/

Stop order activation: trigger price reference, stop-market and stop-limit mechanics, interaction with the CLOB.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Requirements F-08..F-15 (stop-market trigger, stop-limit trigger, cascade, fan-out, SMP interaction, market phase gating, trigger-time notional guard, topology B/C promotion), stop lifecycle context, key design questions, edge cases, 31 acceptance criteria (AC-ST-01..31) |
| [design.md](design.md) | Scope; derivation notes; synthetic command buffer (pre-allocated DirectBuffer); execution report sequencing; cascade handling; trigger-time notional guard; market phase interactions |
