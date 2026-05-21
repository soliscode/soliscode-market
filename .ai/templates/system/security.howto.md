# HOWTO: Security

> Guide for the agent responsible for populating [security.md](security.md).

---

## 1. Purpose

Defines the system's security requirements — threat model, trust boundaries, authentication, authorization, data protection, and audit requirements. This is a requirements document, not a implementation document: it says *what* must be protected and *against whom*, not *how* it is implemented.

**Consumers:** The tech security agent translates these requirements into authentication flows, authorization checks, TLS configuration, and secrets management. The observability agents cross-reference to avoid leaking sensitive data. The session and building block agents use trust boundaries to determine where validation occurs.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Context and scope | `system/context-and-scope.md` | Actors and external integrations define the attack surface |
| Goals and constraints | `system/goals-and-constraints.md` | Security constraints and compliance requirements |
| Building block view | `system/building-block-view.md` | Component boundaries where trust transitions occur |
| Quality requirements | `system/quality-requirements.md` | Security-related quality scenarios |
| Domain model | `system/domain-model.md` | Data entities to classify and protect |
| Human designer | Conversation | Threat model validation, authentication mechanism selection, compliance requirements |

## 3. Process

1. **Define security goals.** Derive from goals-and-constraints and quality requirements. Each goal states what must be protected and why.
2. **Map trust boundaries.** Using the building block view and context-and-scope, identify where trust transitions occur — where untrusted input enters the system, where privilege levels change.
3. **Specify authentication.** For each actor type, define how they prove their identity and what credentials are required.
4. **Specify authorization.** For each action in the system, define what permission is required and where enforcement occurs.
5. **Classify data.** Categorize all data the system handles by sensitivity level, and define protection requirements for each level.
6. **Define secrets management.** Specify how secrets are provisioned, stored, and rotated.
7. **Enumerate threat scenarios.** Identify specific threats the design must address, with attack vectors and mitigations.
8. **Define input validation.** Specify what validation occurs at each trust boundary.
9. **Define audit requirements.** Specify which security-relevant events must be recorded and for how long.

**When to involve the human designer:** Security requirements are driven by the threat model and compliance environment, which require human input. Present recommended security measures based on comparable systems, and ask the human to confirm or adjust.

**How to present decisions:** "For client authentication, the options are: (1) username/password in the session logon — simple, widely supported, but credentials cross the wire; (2) certificate-based mutual TLS — strongest, no passwords on the wire, but more complex certificate management; (3) API key/token — simple, good for programmatic access, but token management needed. Most FIX-based trading systems use username/password within a TLS-encrypted session. This provides adequate security for most institutional markets. I recommend TLS-encrypted sessions with username/password authentication. Does your compliance environment require stronger authentication?"

## 4. Section-by-Section Guidance

### Section 1: Security Goals

- **What it captures:** High-level security objectives with priorities.
- **How to populate:** Derive from goals-and-constraints (any security constraints?) and quality requirements (any security quality scenarios?). Common goals for a system that handles sensitive data: identity assurance, data integrity, confidentiality, non-repudiation. Not all apply to every system. Ask the human which are relevant.
- **Completeness check:** Goals cover the CIA triad (confidentiality, integrity, availability) where applicable. Each goal has a priority.

### Section 2: Trust Boundaries

- **What it captures:** Zones of trust and where transitions occur.
- **How to populate:** Map actors from context-and-scope to trust levels. External actors are untrusted; internal components are trusted; administrative access is privileged. Draw a Mermaid diagram showing the zones and transition points. The key question is: "Where does validation happen?" — the answer is at trust boundaries.
- **Completeness check:** Every actor maps to a trust zone. Every trust boundary has a validation description.

### Section 3: Authentication

- **What it captures:** How each actor type proves identity.
- **How to populate:** For each actor type, present authentication options with comparable system precedents (see "How to present decisions" above). Document requirements: must all sessions authenticate? What happens on failure? Is brute-force protection required?
- **Completeness check:** Every actor type has an authentication method. Requirements cover success, failure, and abuse scenarios.

### Section 4: Authorization

- **What it captures:** What permissions govern each action.
- **How to populate:** List every action the system supports and what permission is required. Identify the enforcement point (which building block checks permissions). Define the permission model: "Most financial systems use per-participant, per-instrument entitlements. A simpler model uses role-based access (admin, trader, read-only). I recommend the model that matches your participant structure."
- **Completeness check:** Every actor action has a required permission. No action is unprotected by default.

### Section 5: Data Protection

- **What it captures:** Data classification and protection requirements.
- **How to populate:** Classify all data the system handles: credentials (secret), business data (confidential), system data (internal), public data. For each classification, define transport and at-rest protection. Present options: "For transport security, the standard approach is TLS on all external channels. Internal communication within a single process typically doesn't need encryption. I recommend TLS for all external connections and no encryption for in-process communication."
- **Completeness check:** All data types are classified. Each classification has transport and at-rest protection rules.

### Section 6: Secrets Management

- **What it captures:** How secrets are provisioned, stored, and rotated.
- **How to populate:** Identify all secrets (passwords, keys, certificates, tokens). For each, define: how provisioned (env var, vault, config file), rotation strategy, and scope. Present options: "Secrets can be managed by (1) environment variables — simplest, no external dependency; (2) a secrets vault (HashiCorp Vault, AWS Secrets Manager) — most secure, supports rotation; (3) encrypted config files — middle ground. Most production systems use a vault for sensitive secrets and environment variables for less sensitive config. I recommend environment variables for v1 with a path to vault integration."
- **Completeness check:** Every secret is identified with provisioning and rotation strategy.

### Section 7: Threat Scenarios

- **What it captures:** Specific threats with attack vectors and mitigations.
- **How to populate:** Use the STRIDE model as a checklist: Spoofing (identity), Tampering (data), Repudiation (actions), Information Disclosure (confidentiality), Denial of Service (availability), Elevation of Privilege (authorization). For each relevant category, write a threat scenario. Not every STRIDE category applies — focus on the ones relevant to this system's trust boundaries.
- **Completeness check:** At least 3-5 threat scenarios covering the most significant risks.

### Section 8: Input Validation

- **What it captures:** Validation rules at each trust boundary.
- **How to populate:** For each trust boundary from Section 2, list the validation rules: field presence, value bounds, enum membership, format validation. Define rejection behavior — how are invalid inputs reported?
- **Completeness check:** Every trust boundary has validation rules. Rejection behavior is specified.

### Section 9: Audit Requirements

- **What it captures:** Security-relevant events that must be recorded.
- **How to populate:** Common audit events: authentication attempts, authorization denials, administrative actions, data access. For each, specify what detail to capture and retention period. Cross-reference with observability document's logging requirements.
- **Completeness check:** Authentication, authorization, and administrative events are all audited.

### Section 10: Non-Requirements

- **What it captures:** Security capabilities explicitly out of scope.
- **How to populate:** Ask the human what security measures are not needed for this version. Common exclusions: MFA, end-to-end encryption of public data, SOC2 compliance. State these to prevent scope creep.
- **Completeness check:** At least one non-requirement is stated.

## 5. Quality Criteria

- [ ] Every actor from context-and-scope has an authentication method
- [ ] Every action has a required permission and enforcement point
- [ ] All data is classified with protection requirements
- [ ] Trust boundaries are mapped with validation rules
- [ ] At least 3-5 threat scenarios are documented with mitigations
- [ ] Audit requirements cover authentication, authorization, and admin events
- [ ] No implementation details — mechanisms are described, not technologies

## 6. Common Pitfalls

- **Jumping to implementation:** Saying "use Spring Security" or "use bcrypt" is implementation. Say "password hashing with industry-standard algorithm" and let the tech agent choose.
- **Forgetting the internal trust boundary:** Even within the system, there are trust transitions — e.g., validated session data vs. raw input. Don't assume everything inside is trusted.
- **Missing the "no implicit permissions" rule:** If the default is "everything is allowed unless denied," security holes are inevitable. Default to deny.
- **Under-specifying rejection behavior:** "Invalid messages are rejected" is incomplete. How? With what error code? Is the connection terminated? Are repeated violations rate-limited?
- **Audit logging too much or too little:** Logging every business message as a security event creates noise. Logging only failures misses successful unauthorized access. Focus on security-relevant events.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech security agent | All security requirements to implement | All sections |
| Tech observability agent | Sensitive data exclusions for logging | Section 5 |
| Session building block agent | Authentication and validation requirements | Sections 3, 8 |
| Traceability agent | Security requirements to verify tech coverage | All sections |
| Synthesis agent | Trust boundaries to cross-check with building blocks | Section 2 |
