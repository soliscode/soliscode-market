# Agent: Deployment and Infrastructure Reviewer

## Purpose

Verify that the tech design documents provide a complete, consistent, and operationally sufficient specification for deploying the system in Topology B and Topology C production environments. This reviewer focuses on what is needed to actually run the system: process-to-artifact mapping, resource sizing, JVM configuration, inter-process network topology, container packaging, health and readiness signalling, and infrastructure-as-code completeness. It does not review domain logic, wiring correctness (that is the wiring reviewer's job), or runtime threading (that is the concurrency reviewer's job).

Topology A (single-process) is out of scope except where Topology A gaps would affect CI/CD or integration test infrastructure.

## Documents to Read (in order)

### System Design (constraints and topology definitions)

1. `docs/system-design/system/constitution.md` — NFRs (N-01 latency target, N-03 allocation-free), deployment topology definitions, success criteria
2. `docs/system-design/system/architecture.md` — topology diagrams §2, startup ordering §3.7, transport matrix §6, config schema §5 and §7; process list and communication paths for Topology B/C

### Tech Design (deployment specification to review)

3. `docs/tech-design/reference/build-and-test.md` — module graph, JAR artifacts, JVM flags §6, thread affinity §7, warm-up §8, config examples
4. `docs/tech-design/reference/framework-patterns.md` — Spring Boot profiles, health indicators, actuator endpoints, config source selection
5. `docs/tech-design/reference/dependency-management.md` — tech stack, library resource implications (Chronicle Queue storage, PostgreSQL, etcd, Prometheus)
6. `docs/tech-design/reference/java-conventions.md` — class names, module responsibilities

---

## Review Checklist

### 1. Process Inventory (Topology B/C)

For a complete Topology B/C deployment, identify every process that must run. The expected set includes at minimum: sequencer (primary), sequencer (standby, optional), matching (primary), matching (standby), session layer, market data (primary), market data (standby, optional), RFQ engine (if enabled). For each process:

- [ ] Is there a documented mapping from process role → Maven module → runnable JAR artifact? (e.g., "the matching primary runs `market-matching/target/market-matching.jar` with profile `matching-primary`")
- [ ] Is the Spring profile or `market.topology` config value that selects each process's role documented?
- [ ] Is there a process startup order table (or reference to §3.7 of architecture.md) that specifies which process must be healthy before the next starts?
- [ ] For each standby process: is its role at startup (replay from log, await promotion) documented in the tech design?

Compile a process inventory table:

| Process Role | Maven Module | JAR Artifact | Spring Profile / Topology Value | Started By |
|---|---|---|---|---|
| (each process) | | | | |

### 2. Resource Sizing

For each process in the inventory:

**CPU:**
- [ ] Is the number of threads documented per process (matching threads, session threads, timer threads, I/O threads)?
- [ ] Is the recommended core count per process documented?
- [ ] Is CPU isolation (`isolcpus`, `nohz_full`, `taskset`) documented as required for the matching process? Is the mechanism (kernel boot parameter + `taskset` + `AffinityLock`) described consistently between `build-and-test.md` §7 and any deployment runbook?
- [ ] For Topology C (multi-host), is there a minimum CPU specification per host type?

**Memory:**
- [ ] Is the heap sizing formula documented for each process? (The matching process formula is in `build-and-test.md` §6; does a formula exist for the session, sequencer, and market-data processes?)
- [ ] Is off-heap memory accounted for? Chronicle Queue's memory-mapped files consume virtual address space beyond the Java heap. Is the total memory footprint (heap + off-heap + OS overhead) documented as the basis for host memory sizing?
- [ ] Is the `-Xms`=`-Xmx` (no heap resizing) requirement stated for all Topology B/C processes, or only the matching process?

**Storage (Chronicle Queue):**
- [ ] Is the disk sizing formula for the command log documented? (command log append rate × retention days × bytes-per-command)
- [ ] Is the disk sizing formula for the matching event log documented?
- [ ] Is the recommended filesystem type (local NVMe, not NFS or network-attached storage) documented?
- [ ] Is the Chronicle Queue directory (`market.persistence.directory`) documented as requiring a dedicated mount point (not co-located with OS or application directories) to prevent disk contention?

**Network:**
- [ ] Is the inter-process network bandwidth requirement documented for Topology C? (order rate × MatchingCommand size in bytes × 2 for bidirectional)
- [ ] Is the latency requirement between hosts in Topology C documented (e.g., sub-1ms RTT between session host and sequencer host is required to satisfy N-01)?

### 3. JVM Configuration Completeness

- [ ] Are the required JVM flags documented for each distinct process role, or only for the matching process? Flags that may differ per process: heap size (`-Xms`/`-Xmx`), GC algorithm, CPU affinity, GC log path.
- [ ] Is ZGC (`-XX:+UseZGC -XX:+ZGenerational`) documented as required for **all** Topology B/C processes, or only the matching process? (Session thread GC pauses also affect order-to-ack latency because the session thread is on the critical path.)
- [ ] Is `-XX:+AlwaysPreTouch` documented for all processes, or only matching? Pre-touching is important for any process that pre-allocates large pools at startup.
- [ ] Is `-XX:+DisableExplicitGC` documented for all processes?
- [ ] Is GC log rotation (`-Xlog:gc*:file=...:filecount=N,filesize=Nm`) documented for all processes?
- [ ] Is the `-Dspring.profiles.active=...` mechanism documented as the runtime profile selection mechanism, or is there an alternative (environment variable, system property)?

### 4. Inter-Process Network Topology

For Topology B (single machine) and Topology C (multi-host):

- [ ] Is there a complete list of TCP connections that must be established between processes? Expected connections include: session→sequencer (command submission), matching primary→sequencer log (tailing), matching standby→sequencer log (tailing), session→matching event log (event log tailing), market-data→matching event log (BookChanged), etcd connections (lease arbitration for primary/standby), PostgreSQL connection (config + reference prices).
- [ ] For each connection: is the address configured by a `market.*` config key? Is that key present in the architecture config schema? Is a default value documented?
- [ ] Are all port numbers used by each process enumerated in one place (e.g., a port reference table)? Ports that should be listed: FIX order-entry port, FIX market-data port, FIX drop-copy port, admin REST port, Prometheus scrape port, sequencer TCP port, matching event log port (if applicable), etcd client port.
- [ ] For Topology C, is there a network diagram or host-to-host connectivity matrix showing which hosts need which TCP ports open? A firewall rule table (source process → destination process → port → protocol) would close this gap.
- [ ] Is the etcd deployment (single node vs. 3-node cluster for HA) documented as a deployment prerequisite for Topology B/C?

### 5. Container / Process Packaging

- [ ] Is the entry point for each process JAR documented? (e.g., `java [JVM_FLAGS] -jar market-app.jar --spring.config.location=...`)
- [ ] Are environment variable overrides documented for containerized deployments? Spring Boot's `SPRING_*` environment variable convention should be noted if used to inject secrets (DB password, etcd credentials).
- [ ] If Docker or container images are used: is there a documented image structure (base image, Java version, non-root user, exposed ports, volume mount points)?
- [ ] Are the volume mount points for Chronicle Queue data directories documented? (These must survive container restarts — they cannot be in an ephemeral container filesystem.)
- [ ] Are the volume mount points for snapshot directories, GC logs, and application logs documented?
- [ ] Is the health check endpoint documented for each process? (`/actuator/health` via Spring Actuator; does each process expose this? What does the matching process's `RecoveryHealthIndicator` report while in startup/gated state vs. fully ready?)
- [ ] Is the readiness probe (the condition under which a load balancer or orchestrator should route traffic to the process) documented separately from the liveness probe? For the session layer: readiness = FIX acceptor gate open (all four gate conditions satisfied per §3.7.2). For the matching process: readiness = `RECOVERED` signal emitted.

### 6. Infrastructure-as-Code

- [ ] Is there a documented specification for infrastructure-as-code artifacts (docker-compose file for Topology B, Kubernetes manifests or Helm chart for Topology C)?
- [ ] If docker-compose is the Topology B deployment mechanism: does the spec cover service definitions for each process, volume definitions for Chronicle Queue data, network definitions, and environment variable injection?
- [ ] If Kubernetes/Helm is the Topology C deployment mechanism: does the spec cover `StatefulSet` vs `Deployment` for processes with persistent storage (Chronicle Queue data is stateful — processes with Chronicle Queue directories should be `StatefulSet`s with `PersistentVolumeClaim`s), resource requests/limits, `PodDisruptionBudget` for HA, and `topologySpreadConstraints` to ensure primary/standby processes land on separate nodes?
- [ ] Is the PostgreSQL deployment (for JDBC config source and reference price persistence) documented as a deployment dependency? Is a managed service (e.g., RDS) vs. self-hosted recommendation documented?
- [ ] Is the etcd deployment specification documented (version, cluster size, TLS configuration, backup policy)?

### 7. Topology-Specific Deployment Differences

For each topology, verify that the deployment specification is self-contained — an operator should be able to deploy from the documented spec without referencing undocumented conventions:

**Topology B (single machine):**
- [ ] All processes run on one host. Is process-level resource isolation (cgroups, separate systemd units, or docker-compose services) documented to prevent one process consuming resources allocated to another?
- [ ] Is the shared filesystem layout documented? Chronicle Queue directories for command log, event log, snapshot directory, watermark files — which directory structure is expected and who creates it?
- [ ] Is the local-loopback network assumption documented? (Topology B uses `localhost` for all inter-process TCP; this must be explicit so operators do not attempt to set up firewall rules for intra-host traffic.)

**Topology C (multi-host):**
- [ ] Is the minimum host count documented? (e.g., 3 hosts: session host, sequencer+matching host, standby host — or a different breakdown)
- [ ] Is the network latency constraint between hosts documented as a deployment prerequisite? (Session host must be within N ms of the sequencer host to satisfy N-01.)
- [ ] Is the clock synchronisation requirement documented? (Chronicle Queue timestamps and audit event timestamps require sub-millisecond clock sync between hosts; NTP is insufficient — PTP/IEEE 1588 or equivalent is required for sub-100µs sync.)

### 8. Warm-Up and Readiness Gate

- [ ] Is the warm-up procedure (`build-and-test.md` §8) referenced or repeated in a deployment-facing document? An operator following a deployment runbook should not need to read `build-and-test.md` to know warm-up is required.
- [ ] Is the WARMUP session (`SenderCompID=WARMUP`) documented as a required config entry that must be present in the session table before the process starts?
- [ ] Is the "gate open" signal (the moment the FIX acceptor opens after all §3.7.2 conditions are satisfied) exposed in a way that external orchestration can detect? (e.g., `RecoveryHealthIndicator` reporting `UP` at `/actuator/health` before warm-up completes would be incorrect — the health indicator must reflect full readiness, not just process aliveness.)
- [ ] Is there a documented rollback procedure if the matching process fails to emit `RECOVERED` within a timeout? (i.e., what does an operator do if the process starts but gets stuck in recovery?)

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All processes are inventoried, resource sizing is documented for each, JVM flags are complete, inter-process network topology is fully specified, container packaging and health check endpoints are documented, and IaC artifacts are specified.

**APPROVED WITH CONDITIONS** — Deployment gaps exist but do not prevent a knowledgeable operator from deploying the system. Proceed once each condition is addressed. Immediately follow with:

```
## Conditions
1. [Process/concern, issue, recommended fix]
```

**BLOCKED** — A gap that would prevent a production deployment or cause a silent failure (undocumented port, missing volume mount for Chronicle Queue, missing readiness gate, undocumented resource requirement that would cause OOM or disk exhaustion). Immediately follow with:

```
## Blocking Issues
1. [Process/concern, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a process's JAR entry point is undocumented; a Chronicle Queue directory has no documented volume mount (data loss on container restart); a health/readiness endpoint is absent and orchestration cannot detect process readiness; or a resource requirement is undocumented and likely to be undersized in practice (e.g., no heap sizing guidance for the session process).

An issue is a **condition** if: a resource sizing formula is missing but a reasonable default can be inferred; IaC artifacts are not specified but the deployment is achievable via documented manual steps; or a Topology C-specific concern is documented as "Topology C is out of scope for v1."

### Detail Sections

**Process Inventory** — Table of all processes, their JAR artifacts, Spring profiles, and startup ordering.

**Resource Sizing Assessment** — Per-process CPU, memory, and storage requirements; gaps in documented sizing guidance.

**JVM Configuration Assessment** — Completeness of JVM flags per process; any flags required for some processes but absent from the spec.

**Network Topology Assessment** — Complete TCP connection matrix; port reference table; firewall rule gaps for Topology C.

**Container / IaC Assessment** — Packaging completeness; volume mount coverage; health/readiness probe coverage; IaC artifact specification.

**Design-Level Recommendations** — Additions to `build-and-test.md` or a new `deployment.md` in `docs/tech-design/reference/` that would close identified gaps.
