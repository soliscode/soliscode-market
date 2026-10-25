# {Project Name} — Concurrency

> Threading model, queues, memory ordering, and allocation strategy.

---

## 1. Threading Model

| Thread / Pool | Owner | Responsibility | Count |
|--------------|-------|---------------|-------|
| {e.g., Main thread} | {Module} | {What it does} | 1 |
| {e.g., Worker pool} | {Module} | {What it does} | {N} |

## 2. Thread Ownership Rules

<!-- Which data is owned by which thread. Shared-nothing vs. shared-with-synchronization. -->

- {Rule 1, e.g., "Each instrument's order book is owned by exactly one thread"}
- {Rule 2, e.g., "No locks on the hot path"}

## 3. Inter-Thread Communication

| Producer | Consumer | Mechanism | Ordering Guarantee |
|----------|----------|-----------|-------------------|
| {Thread A} | {Thread B} | {e.g., SPSC ring buffer} | {e.g., Total order per queue} |

## 4. Memory Ordering

<!-- If using lock-free structures or memory fences. -->

| Operation | Ordering | Notes |
|-----------|----------|-------|
| {operation} | {e.g., Release/Acquire} | {Why this is sufficient} |

## 5. Allocation Strategy

| Path | Allocation Policy | Mechanism |
|------|------------------|-----------|
| {e.g., Hot path} | {Zero allocation} | {Object pools, pre-allocated buffers} |
| {e.g., Cold path} | {Normal allocation} | {Standard constructors} |

## 6. Shutdown Protocol

{How threads are signaled to stop and in what order. How in-flight work is drained.}
