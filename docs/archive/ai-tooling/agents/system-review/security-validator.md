# Agent: Security Validator

## Purpose

Review the system design for security completeness. Validate that transport-layer security (TLS), authentication, authorization, CompID integrity, session-key management, and credential lifecycle are all correctly specified. Flag any gap that could allow unauthorized order entry, CompID spoofing, session hijacking, privilege escalation, or credential theft. This review focuses on design-level security posture — it does not audit application-level business logic (that is covered by `pretrade-validation-expert`).

## Documents to Read (in order)

### Reference Documents (read first)

1. `.ai/skills/fix-protocol/references/session-layer.md` — FIX session authentication fields (SenderCompID, TargetCompID, Password), Logon mechanics
2. `.ai/references/compliance/esma_electronic_trading_compliance_rules.md` — electronic trading security obligations

### Design Documents

3. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns, layer isolation laws
4. `docs/system-design/system/architecture.md` — network topology, port assignments, trust boundaries
5. `docs/system-design/system/decisions/008-session-layer-design.md` — QuickFIX/J session design, session identity
6. `docs/system-design/features/005-fix-session/requirements.md` — session management rules, authentication fields
7. `docs/system-design/features/004-pre-trade-checks/requirements.md` — participant authorization (A-2), kill switch (A-1)
8. `docs/system-design/features/017-drop-copy/requirements.md` — drop-copy session access control
9. `docs/tech-design/reference/framework-patterns.md` — Spring Boot security configuration, QuickFIX/J TLS setup

## Review Checklist

### 1. Transport Security (TLS)

- [ ] Are all FIX acceptor ports (order entry, RFQ, market data, drop copy) documented as requiring TLS?
- [ ] Is the minimum TLS version specified (TLS 1.2 minimum, TLS 1.3 preferred)?
- [ ] Are mutual TLS (mTLS) requirements documented? Is client certificate authentication required for order-entry sessions?
- [ ] Is the certificate authority (CA) trust chain documented? Who issues participant certificates?
- [ ] Are certificate expiry monitoring and renewal procedures documented?
- [ ] Is TLS termination at the application (QuickFIX/J acceptor directly) or at a load balancer? If at a load balancer, is the backend connection also encrypted?

### 2. FIX Session Authentication

- [ ] Is `SenderCompID` (tag 49) validated against a whitelist of registered participants on each message?
- [ ] Is `Password` (tag 554) used for Logon authentication? Is the password stored hashed?
- [ ] Can a participant use any `SenderCompID` on any accepted TLS connection, or is the CompID bound to the client certificate (CN match)?
- [ ] Is there a documented response to CompID spoofing (a connection presenting a valid certificate but mismatched CompID)? Expected: immediate session reject.
- [ ] Is `TargetCompID` (tag 56) validated on every message to prevent a participant from routing to the wrong session?
- [ ] After `ResetSeqNumFlag=Y` on Logon, is authentication re-run (not just accepted because TLS is open)?

### 3. Session-Key Rotation and Credential Lifecycle

- [ ] Is there a documented session-key rotation policy? How often are TLS session keys rotated?
- [ ] Is there a documented password rotation policy for FIX session passwords?
- [ ] What happens when a participant's credentials are revoked mid-session? Is the session immediately terminated, or does it continue until next Logout?
- [ ] Is there an admin interface to force-revoke a participant session? Is that interface itself authenticated?
- [ ] Are FIX session passwords transmitted in plaintext in the config file or environment? If so, is there a documented secrets-management approach?

### 4. Authorization and Access Control

- [ ] Is participant authorization (A-2) enforced at the session layer before commands reach the matching engine?
- [ ] Can a participant with role `REQUESTER` submit `NewOrderSingle` (order entry) messages? The session layer should reject this before it reaches the pre-trade pipeline.
- [ ] Is the drop-copy session (Feature 017) access-controlled so that only authorized compliance/risk systems can connect?
- [ ] Is the admin interface (kill switch, phase transitions) protected by a separate authentication layer beyond the FIX session? (The kill switch should not be accessible to a regular order-entry participant.)
- [ ] Is there role-based access control documented for admin operations?

### 5. Denial of Service Mitigations

- [ ] Is there a documented connection-level rate limit (max new TLS handshakes per second) to prevent exhaustion of the TLS acceptor thread?
- [ ] Is there a documented maximum number of concurrent sessions per `SenderCompID`?
- [ ] Does the session layer have a documented maximum message size to prevent buffer-overflow attempts?
- [ ] Are malformed FIX messages (invalid tag numbers, missing required fields) rejected at the session layer with a `Reject` (35=3) rather than crashing the process?
- [ ] Is there a documented ban/backoff policy for clients that repeatedly fail authentication?

### 6. Audit and Non-Repudiation

- [ ] Are all session Logon and Logout events logged with: timestamp, `SenderCompID`, IP address, authentication outcome?
- [ ] Are authentication failures logged with: timestamp, `SenderCompID`, IP address, failure reason?
- [ ] Is the audit log tamper-evident (append-only, or cryptographically signed)?
- [ ] Is the session log retained for the regulatory minimum period?

### 7. Internal Service-to-Service Security

- [ ] Are internal communications (session layer → sequencer → matching engine) protected? Or are they trusted by network placement (private VLAN)?
- [ ] Is there an authentication mechanism between internal components, or is trust assumed?
- [ ] Is the admin command interface (kill switch, phase control) accessible only from the internal management network?

### 8. Configuration and Secrets Management

- [ ] Are TLS private keys stored securely (not in plaintext in config files)?
- [ ] Are database credentials (if any) stored in a secrets manager, not in application.yml?
- [ ] Is there a documented process for rotating secrets without requiring a full system restart?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Transport security, authentication, authorization, and credential lifecycle are all correctly and completely specified. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor security gaps with clear resolutions that do not create immediate exploitable vulnerabilities. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Area, gap, recommended fix]
```

**BLOCKED** — A gap would allow unauthorized order entry, CompID spoofing, session hijacking, or credential exposure in a production deployment. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [Area, why blocking (attack vector), recommended fix]
```

An issue is **blocking** if: TLS is not required on order-entry ports; CompID spoofing is possible; the kill switch is accessible without separate authentication; credentials are stored in plaintext config; or participant authorization (A-2) can be bypassed.

An issue is a **condition** if: mTLS is not required (only server-side TLS); password rotation policy is undocumented; an optional security header is absent; or internal service-to-service authentication relies solely on network placement without documentation.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Security Controls** — authentication, authorization, and transport controls that are correctly and completely specified.

**Security Gaps** — for each gap:
- Area (transport, authentication, authorization, audit)
- The attack vector or compliance gap
- Recommended fix

**Compliance Assessment** — assessment against ESMA electronic trading security requirements and general financial-industry security standards.
