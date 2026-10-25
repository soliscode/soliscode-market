# State Machine References

Complete FIX-specification state machines for order and RFQ/quote lifecycles. These files document every state and transition defined by the FIX protocol specification, not only the states used in the current system design.

| File | Contents |
|------|----------|
| [order-lifecycle.md](order-lifecycle.md) | Complete order state machine — all OrdStatus and ExecType combinations, triggers, transition rules, and FIX message flows |
| [rfq-lifecycle.md](rfq-lifecycle.md) | Complete RFQ and per-dealer quote state machines — all states from QuoteRequest through execution or expiry |
