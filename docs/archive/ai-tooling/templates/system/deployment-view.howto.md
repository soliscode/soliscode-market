# HOWTO: Deployment View

> Guide for the agent responsible for populating [deployment-view.md](deployment-view.md).

---

## 1. Purpose

Maps building blocks to deployment topologies — how the system's logical components are arranged on physical or virtual infrastructure. Defines the supported topologies, infrastructure requirements, configuration, and operational concerns.

**Consumers:** The tech assembly-and-config agent uses topologies to design startup/shutdown sequences and configuration profiles. The tech observability agent designs monitoring based on deployment structure. The deployment view is the bridge between "what the system does" and "how it runs."

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Building block view | `system/building-block-view.md` | Blocks to map to deployment units |
| Runtime view | `system/runtime-view.md` | Data flows that must be realizable in the topology |
| Quality requirements | `system/quality-requirements.md` | Availability, scalability, and latency constraints |
| Solution strategy | `system/solution-strategy.md` | Processing model and communication approach |
| Goals and constraints | `system/goals-and-constraints.md` | Infrastructure constraints |
| Human designer | Conversation | Target environments, operational requirements |

## 3. Process

1. **Identify deployment topologies.** Most systems support more than one topology — at minimum a development topology (single process, in-memory) and a production topology (multi-process, single machine or mu;lti-process multi-machine). Ask the human what environments the system must run in.
2. **Map blocks to topology.** For each topology, show which building blocks run where (same process, separate processes, separate hosts). Verify that the runtime data flows are realizable in each topology.
3. **Define infrastructure requirements.** For each component in each topology, specify resource needs (CPU, memory, disk, network). Be specific enough to size infrastructure, but not so specific that it becomes a hardware specification.
4. **Document configuration.** Define how topology is selected (config file, environment variable, CLI flag) and what parameters control deployment behavior.
5. **Address operational concerns.** Cover monitoring, scaling, and backup/recovery at the deployment level.

**When to involve the human designer:** Topology decisions depend on operational requirements that the agent can't derive from other documents. Ask the human about target environments, scaling requirements, and operational constraints. When presenting topology options, cite comparable systems.

**How to present decisions:** "For a matching engine, common topologies are: (1) all-in-one process — simplest, lowest latency, no network overhead, used by most single-venue matching engines; (2) split by function — session handling on one host, matching on another, connected by network — adds latency but allows independent scaling; (3) distributed — instrument sharded onto multiple processes, maximum scalability but significant operational complexity. For a system with your throughput requirements, I recommend starting with all-in-one for production with the option to split later. Do you have operational requirements that push toward a different topology?"

## 4. Section-by-Section Guidance

### Section 1: Deployment Topologies

- **What it captures:** Each supported topology with a diagram and characteristics.
- **How to populate:** Define at least two topologies: a development/test topology (typically single-process) and a production topology. For each, draw a Mermaid diagram showing hosts/processes and which blocks run in each. List the key characteristics and trade-offs. When the production topology is unclear, present 2-3 options with recommendations based on comparable systems.
- **Completeness check:** Every building block appears in every topology. Each topology has a clear description of when to use it.

### Section 2: Infrastructure Requirements

- **What it captures:** Resource requirements per component per topology.
- **How to populate:** Derive from quality requirements (throughput implies CPU, working set implies memory, durability implies disk). Be honest about uncertainty — "estimated 2-4 GB heap for 1M active orders" is better than a precise number that's wrong. When unsure, present the calculation: "Each active order consumes approximately X bytes. At 100,000 concurrent orders, that's Y MB. With headroom, I'd recommend Z GB. Does that match your expected order volume?"
- **Completeness check:** Every component in the production topology has resource requirements stated.

### Section 3: Configuration

- **What it captures:** How topology is selected and configured.
- **How to populate:** Define the configuration parameters that control deployment behavior (e.g., transport type, persistence directory, port numbers). Each parameter needs allowed values, a default, and a description. Derive from the building block interfaces and solution strategy.
- **Completeness check:** Topology selection is configurable — not hardcoded. Every topology-dependent behavior has a configuration parameter.

### Section 4: Operational Concerns

- **What it captures:** How the system is monitored, scaled, and recovered in production.
- **How to populate:** Address at minimum: monitoring (what to watch), scaling (how to handle increased load), and backup/recovery (how to restore after failure). When the approach is unclear, present options: "For scaling, this system can (1) scale vertically — larger host, more CPU, faster disk — which is simplest for a single-venue matching engine, or (2) scale horizontally — shard by instrument across multiple processes. Most matching engines scale vertically first and shard only when a single host can't keep up. I recommend vertical scaling as the primary strategy with a sharding plan for future growth."
- **Completeness check:** Monitoring, scaling, and backup/recovery are all addressed.

## 5. Quality Criteria

- [ ] At least two topologies are defined (development and production)
- [ ] Every building block appears in every topology
- [ ] Runtime data flows from the runtime view are realizable in each topology
- [ ] Infrastructure requirements are specific enough to size infrastructure
- [ ] Configuration parameters cover all topology-dependent behavior
- [ ] Operational concerns address monitoring, scaling, and recovery
- [ ] No technology-specific implementation details — stay at the architectural level

## 6. Common Pitfalls

- **Only one topology:** Developers need a single-process topology for local development. Production may need something different. If you only define production, developers will improvise.
- **Topology doesn't support the runtime flows:** If the runtime view assumes synchronous in-process calls but the deployment view puts those blocks on separate hosts, there's a conflict. Verify compatibility.
- **Missing the development topology:** A topology where everything runs in one process with in-memory transports is essential for developer productivity and fast testing.
- **Over-specifying hardware:** "4-core Intel Xeon E5-2680 v4" is too specific. "4+ CPU cores, 8 GB RAM, SSD storage" is the right level.
- **Ignoring operational concerns:** A system that's impossible to monitor or recover is architecturally deficient, even if the functional design is perfect.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech assembly-and-config agent | Topologies and config parameters | Sections 1, 3 |
| Tech observability agent | What to monitor in each topology | Section 4 |
| Tech persistence agent | Storage requirements and recovery approach | Sections 2, 4 |
| Synthesis agent | Topology compatibility with runtime view | Section 1 |
| Pla implementation-order agent | Which topology to target first | Section 1 |
