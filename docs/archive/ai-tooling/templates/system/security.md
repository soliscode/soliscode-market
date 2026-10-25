# {Project Name} — Security

> Threat model, trust boundaries, authentication and authorization requirements, and data protection.

---

## 1. Security Goals

<!-- What must the system protect, and against whom? -->

| ID | Goal | Priority | Description |
|----|------|----------|-------------|
| S-1 | {e.g., Client identity assurance} | Must | {e.g., Only authenticated participants may submit orders} |
| S-2 | {e.g., Order integrity} | Must | {e.g., Orders cannot be modified or injected by third parties} |
| S-3 | {e.g., Confidentiality} | Should | {e.g., Participant order flow is not visible to other participants} |

## 2. Trust Boundaries

<!-- Where does the system's trust perimeter lie? What is trusted vs. untrusted? -->

| Zone | Description | Trust Level |
|------|-------------|-------------|
| {e.g., External client network} | {e.g., FIX connections from participants} | Untrusted |
| {e.g., Internal processing} | {e.g., Matching engine, sequencer} | Trusted |
| {e.g., Administrative access} | {e.g., Ops tooling, configuration} | Privileged |

```mermaid
graph TD
    subgraph "Untrusted"
        client["Client"]
    end
    subgraph "Trust Boundary"
        ingress["Ingress / Session Layer"]
    end
    subgraph "Trusted"
        core["Core Processing"]
    end
    client -->|"validated at boundary"| ingress
    ingress -->|"trusted commands"| core
```

## 3. Authentication

<!-- How are actors identified? What credentials are required? -->

| Actor | Authentication Method | Credential Type |
|-------|----------------------|-----------------|
| {e.g., Trading participant} | {e.g., FIX Logon} | {e.g., Username + password} |
| {e.g., Market operator} | {e.g., Admin API} | {e.g., mTLS certificate} |

### Requirements

- {e.g., All client sessions must authenticate before any business messages are accepted}
- {e.g., Failed authentication must not reveal whether the username or password was incorrect}
- {e.g., Brute-force protection: max N attempts per source within time window}

## 4. Authorization

<!-- What controls govern who can do what? -->

| Action | Required Entitlement | Enforcement Point |
|--------|---------------------|-------------------|
| {e.g., Submit order on instrument X} | {e.g., Trading permission for X} | {e.g., Session layer} |
| {e.g., Cancel another firm's order} | {e.g., Not permitted} | {e.g., Session layer} |
| {e.g., Halt trading} | {e.g., Market operator role} | {e.g., Admin interface} |

### Permission Model

<!-- How are permissions structured? Roles, capabilities, per-instrument entitlements? -->

- {e.g., Permissions are per-participant, per-instrument}
- {e.g., A participant may have read-only market data access without trading rights}
- {e.g., No implicit permissions — all access must be explicitly granted}

## 5. Data Protection

### Data Classification

| Classification | Description | Examples |
|---------------|-------------|----------|
| {e.g., Secret} | {e.g., Must never be stored in plaintext or logged} | {e.g., Passwords, API keys} |
| {e.g., Confidential} | {e.g., Visible only to authorized parties} | {e.g., Order details, positions} |
| {e.g., Internal} | {e.g., Not exposed externally but not sensitive} | {e.g., System metrics, config} |
| {e.g., Public} | {e.g., Freely distributable} | {e.g., Market data, instrument list} |

### Transport Security

| Channel | Requirement |
|---------|-------------|
| {e.g., Client connections} | {e.g., TLS required, minimum version 1.2} |
| {e.g., Internal component communication} | {e.g., In-process — no wire encryption needed} |
| {e.g., Administrative access} | {e.g., mTLS required} |

### Data at Rest

| Data | Protection Requirement |
|------|----------------------|
| {e.g., Credentials store} | {e.g., Encrypted, access-controlled} |
| {e.g., Command log} | {e.g., Integrity-protected, access-controlled} |
| {e.g., Audit trail} | {e.g., Append-only, tamper-evident} |

## 6. Secrets Management

<!-- How are secrets provisioned, stored, and rotated — from a requirements perspective, not implementation. -->

| Requirement | Description |
|-------------|-------------|
| **Provisioning** | {e.g., Secrets must not be committed to source control or passed as CLI arguments} |
| **Rotation** | {e.g., All secrets must be rotatable without system downtime} |
| **Scope** | {e.g., Each component receives only the secrets it needs} |
| **Audit** | {e.g., Secret access must be logged} |

## 7. Threat Scenarios

<!-- Specific threats the design must address. -->

### {Threat Name}

| Element | Description |
|---------|-------------|
| **Threat** | {e.g., Unauthorized order submission} |
| **Attacker** | {e.g., External actor with network access} |
| **Attack vector** | {e.g., Spoofed FIX session} |
| **Impact** | {e.g., Fraudulent trades executed} |
| **Mitigation** | {e.g., Mandatory authentication, session-level authorization checks} |

### {Threat Name}

| Element | Description |
|---------|-------------|
| **Threat** | {e.g., Message tampering} |
| **Attacker** | {e.g., Man-in-the-middle} |
| **Attack vector** | {e.g., Unencrypted network segment} |
| **Impact** | {e.g., Modified order parameters} |
| **Mitigation** | {e.g., TLS on all external channels} |

## 8. Input Validation

<!-- What validation is performed at trust boundaries? -->

| Boundary | Validation Rules |
|----------|-----------------|
| {e.g., FIX message ingress} | {e.g., All required fields present, values within domain bounds, enum membership} |
| {e.g., Admin API} | {e.g., Schema validation, parameter bounds, authorization re-check} |

### Rejection Behavior

- {e.g., Invalid messages rejected with specific error code, not silently dropped}
- {e.g., Repeated invalid messages trigger rate limiting or session termination}

## 9. Audit Requirements

<!-- What security-relevant events must be recorded? -->

| Event | Required Detail | Retention |
|-------|----------------|-----------|
| {e.g., Authentication attempt} | {e.g., Timestamp, source, success/failure, reason} | {e.g., 1 year} |
| {e.g., Authorization denial} | {e.g., Timestamp, session, action, required permission} | {e.g., 1 year} |
| {e.g., Administrative action} | {e.g., Timestamp, operator, action, parameters} | {e.g., 1 year} |

## 10. Non-Requirements

<!-- Security capabilities explicitly out of scope. -->

- {e.g., End-to-end encryption of market data — public information}
- {e.g., Multi-factor authentication — not required for v1}
