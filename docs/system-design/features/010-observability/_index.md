# docs/features/010-observability/

Metrics and observability: hot-path counters, latency histograms, throughput gauges, and Prometheus/StatsD export.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Requirements O-01..O-08 (counter accuracy, latency percentiles, queue-depth gauges, JVM metrics, business metrics, Prometheus endpoint, StatsD push, metric tag conventions), full metric catalogue (latency, throughput, queue health, JVM/GC, business/book-state, error-rate metrics with names, types, tags, and descriptions) |
| [design.md](design.md) | Off-heap counter slot architecture; MetricsReporter thread design; Prometheus and StatsD export backends; structured JSON log format and event catalogue; rejection code catalogue; thread constraint enforcement; Log4j2 async logger configuration |
