# {Project Name} — Dependency Management

> Versions, policies, and update strategy.

---

## 1. Dependency Table

| Dependency | Version | Module(s) | Purpose | License |
|-----------|---------|-----------|---------|---------|
| {dependency} | {version} | {where used} | {why needed} | {license} |

## 2. Version Policy

- {Policy 1, e.g., "Pin all versions explicitly — no dynamic ranges"}
- {Policy 2, e.g., "Security patches applied within 48 hours"}
- {Policy 3, e.g., "Major version upgrades require ADR"}

## 3. BOM / Parent POM

<!-- If using a bill-of-materials or parent POM for version management. -->

{Description of version management approach.}

## 4. Update Strategy

| Frequency | Scope | Process |
|-----------|-------|---------|
| {e.g., Weekly} | {Patch versions} | {Automated PR} |
| {e.g., Quarterly} | {Minor versions} | {Manual review} |
| {e.g., As needed} | {Major versions} | {ADR + migration plan} |
