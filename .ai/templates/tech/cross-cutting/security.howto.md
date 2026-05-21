# HOWTO: Security

> Guide for the agent responsible for populating [security.md](security.md).

---

## 1. Purpose

Maps system-level security requirements to concrete authentication mechanisms, authorization enforcement, secrets management, transport security, and sensitive data handling. Defines trust boundaries at the module level and input validation at each boundary.

**Consumers:** Module design agents use security interfaces and validation rules in their designs. The assembly-and-config agent wires authentication and authorization services. The test infrastructure agent creates security test helpers. The traceability agent verifies security quality requirements are addressed.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| System security | `system/security.md` | Security requirements to realize |
| Quality requirements | `system/quality-requirements.md` | Security-related quality scenarios |
| Building block view | `system/building-block-view.md` | Component boundaries that define trust zones |
| Deployment view | `system/deployment-view.md` | Network topology for transport security |
| Tech stack | `tech/reference/tech-stack.md` | Security libraries and frameworks |
| API contracts | `system/api-contracts.md` | Protocol-level authentication (e.g., FIX Logon) |
| Human designer | Conversation | Security policy, compliance requirements |

## 3. Process

1. **Map trust zones to modules.** Define which modules are in the untrusted zone (facing external input) and which are in the trusted zone (processing validated commands).
2. **Design authentication.** Map the system-level authentication requirements to concrete mechanisms — protocol-level auth (FIX Logon), API keys, certificates, etc.
3. **Design authorization.** Map permissions to enforcement points in specific modules.
4. **Define secrets management.** How are credentials, keys, and certificates stored, loaded, and rotated?
5. **Configure transport security.** TLS configuration, cipher suites, certificate management.
6. **Define sensitive data handling.** What gets redacted in logs, how sensitive data is cleared from memory.

**When to involve the human designer:** Security policy decisions (what authentication mechanism, what permissions model) need human confirmation. Always propose based on the system security requirements and industry standards.

**How to present decisions:** "For client authentication, the options are: (1) FIX Logon with username/password — standard for FIX-based exchanges, supported by all FIX engines. (2) Mutual TLS — certificate-based, stronger authentication, but more complex certificate management. (3) API key in Logon message — simpler than passwords, common in crypto exchanges. Most institutional FIX venues use option 1 (username/password in Logon) with TLS for transport encryption. I recommend this approach as it's the industry standard and compatible with all FIX client libraries. For internal services, no authentication is needed since they communicate in-process."

## 4. Section-by-Section Guidance

### Section 1: Authentication

- **What it captures:** How clients prove identity, credential validation flow, and session lifecycle.
- **How to populate:** Derive from the API contracts (protocol-level authentication messages) and system security requirements. For each authentication mechanism, specify the module that implements it, the credential validation flow (step by step), and the session lifecycle (what happens on success, failure, timeout). When the protocol has standard authentication, follow it: "FIX 4.4 Logon is the standard authentication mechanism. The session module validates credentials against a credential store. On success, a session is established with the participant ID. On failure, a Logout with reason is sent and the connection is closed."
- **Completeness check:** Every actor from context-and-scope has an authentication path. Session lifecycle covers creation, timeout, and forced termination.

### Section 2: Authorization

- **What it captures:** Permissions and enforcement points.
- **How to populate:** Map each operation to the required permission and the module/class that enforces it. Derive from feature requirements (who can do what). When the permission model could be structured multiple ways, recommend: "For order submission, I recommend a whitelist model — each participant has a set of instruments they're authorized to trade. The session module checks the whitelist before forwarding to matching. This keeps authorization at the trust boundary and the matching engine permission-free. Most exchanges enforce instrument-level entitlements at the gateway."
- **Completeness check:** Every operation from the API contracts has an authorization rule. Enforcement points are in the correct modules (at trust boundaries).

### Section 3: Secrets Management

- **What it captures:** How secrets are stored, loaded, and rotated.
- **How to populate:** For each type of secret (TLS keystore passwords, database credentials, API keys), specify the source (environment variable, vault, config file) and rotation strategy. Recommend based on the deployment environment: "For keystore passwords, I recommend environment variables injected at deployment time — this is the simplest approach for single-process deployments. For database credentials in production, a secrets vault (HashiCorp Vault) with lease-based rotation is more secure. Most production systems use vault-based secrets for anything that needs rotation."
- **Completeness check:** Every secret in the system has a source and rotation strategy. No secret is hardcoded in configuration files.

### Section 4: Transport Security

- **What it captures:** TLS configuration and certificate management.
- **How to populate:** For each network channel, specify the TLS version, cipher suites, and certificate configuration. When the deployment is single-process with in-memory transport, state it: "Internal communication uses in-process transport — no TLS needed. Client-facing FIX sessions use TLS 1.3 with the server certificate in a PKCS12 keystore." Recommend cipher suites: "I recommend the TLS 1.3 default cipher suites — they provide forward secrecy and AEAD. No need to customize unless compliance requires specific ciphers."
- **Completeness check:** Every external-facing network channel has TLS configuration. Certificate renewal process is documented.

### Section 5: Sensitive Data Handling

- **What it captures:** Logging redaction and memory clearing rules.
- **How to populate:** Classify data types (secret, PII, internal) and define handling rules for each. Standard rules: "Client credentials are never logged. Account IDs are masked in logs (show last 4 characters). Order details are logged at DEBUG only. Password char arrays are zeroed after validation." Present as baseline: "These are standard sensitive data handling practices. Most financial systems follow similar redaction rules."
- **Completeness check:** Every data type that could be sensitive has a classification and handling rule. Logging rules are consistent with the observability document.

### Section 6: Security Boundaries

- **What it captures:** Trust zones mapped to modules, with input validation at each boundary.
- **How to populate:** Derive from the building block view. Modules facing external input are untrusted — they validate everything. Modules behind the trust boundary assume validated input. For each boundary, specify what's validated and what happens on failure: "The session module is the trust boundary. All FIX messages are validated: field types checked, ranges verified, enum values confirmed. Invalid messages are rejected with a Business Message Reject. The matching module receives only validated commands — it does not re-validate."
- **Completeness check:** Every module is assigned to a trust zone. Every trust boundary has validation rules and rejection behavior.

## 5. Quality Criteria

- [ ] Every actor has an authentication path
- [ ] Every operation has an authorization rule with an enforcement point
- [ ] Every secret has a source and rotation strategy
- [ ] External-facing channels have TLS configuration
- [ ] Sensitive data has classification and handling rules
- [ ] Trust boundaries are mapped to modules with validation rules
- [ ] No secret is hardcoded in configuration files
- [ ] Security controls are at the trust boundary, not scattered throughout

## 6. Common Pitfalls

- **Authorization in the wrong layer:** Authorization checks belong at the trust boundary (session/gateway layer), not deep in the matching engine. Putting checks on the hot path adds latency and violates layer isolation.
- **Hardcoded secrets:** Passwords in `application.yml` are a security vulnerability. Use environment variables or a secrets vault.
- **Over-validating behind the trust boundary:** If the session layer validates all input, the matching engine should not re-validate. Double validation wastes cycles and violates the trust zone design.
- **Logging sensitive data:** Default log formatters may include full message payloads, which could contain credentials. Ensure structured logging with explicit field selection.
- **Missing certificate rotation:** TLS certificates expire. If the renewal process isn't documented, expired certificates will cause outages.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Security interfaces and validation rules | Sections 1, 2, 6 |
| Assembly-and-config agent | Authentication service wiring, TLS configuration | Sections 1, 3, 4 |
| Test infrastructure agent | Security test helpers and test credentials | Sections 1, 2 |
| Observability agent | Redaction rules for logging | Section 5 |
| Traceability agent | Security quality requirement coverage | All sections |
