# HOWTO: Dependency Management

> Guide for the agent responsible for populating [dependency-management.md](dependency-management.md).

---

## 1. Purpose

Provides the complete inventory of third-party dependencies with versions, module assignments, purposes, and licenses. Documents version policies and update strategies to keep dependencies current and secure.

**Consumers:** Module design agents reference this to confirm available libraries. The build-and-ci agent uses it for dependency declarations. Security review checks licenses and known vulnerabilities. The tech synthesis agent verifies that every dependency is justified.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Tech stack | `tech/reference/tech-stack.md` | Primary technologies that introduce dependencies |
| Module designs | `tech/modules/*/module-design.md` | Per-module dependency needs |
| Cross-cutting concerns | `tech/cross-cutting/*.md` | Libraries used for serialization, metrics, persistence, etc. |
| Build and CI | `tech/reference/build-and-ci.md` | Module graph for dependency scoping |
| Human designer | Conversation | License policy, update cadence preferences |

## 3. Process

1. **Inventory all dependencies.** Scan the tech stack, module designs, and cross-cutting concern documents. For each technology or library referenced, determine the exact dependency coordinates (group/artifact/version).
2. **Assign dependencies to modules.** Each dependency should be scoped to the narrowest set of modules that need it. Avoid making every dependency project-wide.
3. **Record purposes and licenses.** For each dependency, document why it's needed and its license. Flag any copyleft licenses for human review.
4. **Define version policy.** Propose standard policies for the ecosystem. Most projects pin exact versions and use a BOM for version alignment.
5. **Define update strategy.** Propose a cadence for checking and applying updates. Distinguish security patches (urgent) from feature updates (planned).

**When to involve the human designer:** License policy and update cadence are organizational decisions. Propose standard practices and let the human confirm. Never ask "How should we manage versions?" — propose the ecosystem standard and ask if they want to deviate.

**How to present decisions:** "For version management, the standard Maven approach is: (1) pin all versions explicitly in a parent POM — no dynamic version ranges; (2) use Spring Boot's BOM for Spring-managed dependencies to ensure compatibility; (3) use `maven-enforcer-plugin` to reject SNAPSHOT dependencies in release builds. This is the most common approach for production Java projects and prevents version drift. I recommend this approach. For update cadence: security patches within 48 hours, minor version updates quarterly, major version updates as-needed with an ADR. Does this cadence work for your team?"

## 4. Section-by-Section Guidance

### Section 1: Dependency Table

- **What it captures:** Complete inventory of all third-party dependencies.
- **How to populate:** For each dependency: group:artifact coordinates, exact pinned version, which module(s) use it, why it's needed, and its license. Derive from the tech stack (primary technologies), module designs (library references), and cross-cutting concerns (framework libraries). When a dependency is transitive (pulled in by another), only list it if the project directly uses its API. Organize the table by category (framework, serialization, testing, etc.) for readability.
- **Completeness check:** Every library referenced in any tech design document has an entry. Every entry has an exact version (not "latest"). Every entry has a license.

### Section 2: Version Policy

- **What it captures:** Rules for how versions are specified and managed.
- **How to populate:** Propose the ecosystem standard. For Maven: "Pin all versions explicitly — no dynamic ranges. Use properties in the parent POM for version numbers. Use the `maven-enforcer-plugin` to reject SNAPSHOT dependencies in releases." For npm: "Pin exact versions in `package.json`. Use `package-lock.json` for full dependency tree locking." Present as settled unless the human has specific requirements: "These are standard practices for production Java projects. Any deviations needed?"
- **Completeness check:** The policy addresses: how versions are specified, how version conflicts are resolved, and how SNAPSHOT/pre-release dependencies are handled.

### Section 3: BOM / Parent POM

- **What it captures:** How version alignment is managed across modules.
- **How to populate:** If the project uses a framework with a BOM (e.g., Spring Boot), document which BOM is used and what it manages. Document the parent POM structure for multi-module projects. When no BOM is available, describe how versions are centralized: "All dependency versions are declared as properties in the root POM. Module POMs reference properties, never literal versions."
- **Completeness check:** The version management approach is clear enough that a developer knows where to change a version.

### Section 4: Update Strategy

- **What it captures:** How and when dependencies are updated.
- **How to populate:** Propose a tiered strategy based on urgency. Common approach: security patches (ASAP, within 48 hours), patch versions (monthly or automated), minor versions (quarterly, manual review), major versions (as-needed, requires ADR). When the ecosystem has automated update tools, recommend them: "Dependabot (GitHub) or Renovate can automate patch-version PRs. I recommend Dependabot for patch versions and manual review for minor/major. This balances security with stability."
- **Completeness check:** The strategy covers security patches, patch updates, minor updates, and major updates. Each tier has a cadence and a process.

## 5. Quality Criteria

- [ ] Every third-party library referenced in any tech design document has an entry
- [ ] All versions are exact — no ranges, no "latest"
- [ ] Every dependency has a stated purpose and license
- [ ] Module scoping is narrow — dependencies aren't unnecessarily project-wide
- [ ] Version policy covers version pinning, conflict resolution, and pre-release handling
- [ ] Update strategy covers security patches, minor updates, and major updates
- [ ] No copyleft license is present without explicit human approval

## 6. Common Pitfalls

- **Missing transitive dependencies that are directly used:** If the code imports a class from a transitive dependency, it should be declared as a direct dependency. Otherwise, a version change upstream could break the build.
- **Version ranges:** Dynamic versions (`[1.0,2.0)`) make builds non-reproducible. Always pin exact versions.
- **License surprises:** A dependency with a GPL or AGPL license can impose obligations on the entire project. Flag these immediately.
- **Forgetting test-scope dependencies:** Test frameworks, assertion libraries, and mocking frameworks are dependencies too. Include them with `test` scope.
- **Stale versions:** Document when the dependency table was last audited. Versions go stale faster than any other design artifact.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Build-and-ci agent | Dependency declarations for build configuration | Sections 1, 3 |
| Module design agents | Available libraries for implementation decisions | Section 1 |
| Security review | License compliance and vulnerability assessment | Sections 1, 4 |
| Tech synthesis agent | Verification that all dependencies are justified | Section 1 |
| Developers | Version lookup and update procedures | Sections 1, 4 |
