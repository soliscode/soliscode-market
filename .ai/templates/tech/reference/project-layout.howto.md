# HOWTO: Project Layout

> Guide for the agent responsible for populating [project-layout.md](project-layout.md).

---

## 1. Purpose

Defines the directory structure, file placement conventions, and package organization for the project. This ensures all agents and developers place files consistently and can find code by convention.

**Consumers:** All code generation agents use this to determine where to place generated files. Module design agents use it to organize classes into packages. The build-and-ci agent uses it to configure build paths. Developers use it to navigate the codebase.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Tech stack | `tech/reference/tech-stack.md` | Language and build tool determine layout conventions |
| Build and CI | `tech/reference/build-and-ci.md` | Module graph defines the top-level directory structure |
| Building block view | `system/building-block-view.md` | Components to map to modules/packages |
| Coding conventions | `tech/reference/coding-conventions.md` | Naming patterns for files and packages |
| Human designer | Conversation | Custom layout preferences |

## 3. Process

1. **Start from the build tool's standard layout.** Maven projects use `src/main/java` and `src/test/java`. Gradle, Cargo, Go — each has a canonical layout. Use it without modification unless there's a specific reason to deviate.
2. **Define the top-level directory tree.** One directory per module (from the module graph), plus `docs/` and `config/` directories.
3. **Define the package/namespace organization.** Map building blocks to packages within each module. Use a consistent base package.
4. **Document file naming conventions.** Derive from coding conventions — interface files, implementation files, test files, configuration files.
5. **Document generated code locations.** If the project uses code generation, specify where generated files go and whether they're gitignored.
6. **List configuration file locations.** Where do YAML configs, logging configs, and schema files live?

**When to involve the human designer:** Standard layouts are non-negotiable — use the build tool's convention. Only involve the human if the project has unusual requirements (e.g., multiple source roots, non-standard generated code placement). Never ask "What directory structure should we use?" — propose the standard layout and ask if any deviations are needed.

**How to present decisions:** "Maven projects use the standard layout: `src/main/java/` for production code and `src/test/java/` for tests. The multi-module structure follows from the module graph — one directory per module. The only project-specific decision is the base package. I recommend `com.soliscode.market` to match the project identity. The full package for the matching module would be `com.soliscode.market.matching`. Any preferences?"

## 4. Section-by-Section Guidance

### Section 1: Top-Level Directory Tree

- **What it captures:** The root-level directory structure.
- **How to populate:** One directory per module from the build module graph, plus standard project directories (`docs/`, `config/`). Use ASCII art tree format for clarity. This is almost entirely derivable from the module graph — present it as settled: "The top-level structure follows directly from the module graph with 9 modules. Each module has the standard Maven layout."
- **Completeness check:** Every module from the module graph has a directory. Standard project directories (docs, config) are included.

### Section 2: Module Source Layout

- **What it captures:** Standard directory layout within each module.
- **How to populate:** This is determined by the build tool — Maven, Gradle, Cargo, etc. each has a canonical layout. Document it once and state it applies to all modules. No decisions needed: "All modules follow the standard Maven layout."
- **Completeness check:** Production source, test source, resources, and test resources are all specified.

### Section 3: Package / Namespace Organization

- **What it captures:** Package hierarchy within each module.
- **How to populate:** Define the base package, then show how each module extends it. Common pattern: `{base}.{module}` for public API, `{base}.{module}.internal` for implementation details. When a module has sub-packages, propose a structure: "The matching module could use flat organization (`com.soliscode.market.matching` with all classes) or sub-packages (`matching.orderbook`, `matching.stoplist`). Most matching engine codebases use sub-packages for distinct subsystems. I recommend sub-packages for modules with more than 10 classes."
- **Completeness check:** Every module has its package path specified. The `internal` convention (or equivalent) is documented.

### Section 4: File Naming Conventions

- **What it captures:** Naming patterns for different file types.
- **How to populate:** Derive from coding conventions. Document patterns for interfaces, implementations, tests, and configuration files. These are almost entirely determined by the language ecosystem — present as settled: "Java interfaces use PascalCase without prefix (`OrderBook.java`). Implementations use descriptive PascalCase (`ClobOrderBook.java`). Tests append `Test` (`ClobOrderBookTest.java`). This follows the standard Java convention."
- **Completeness check:** Every file type the project uses has a naming convention.

### Section 5: Generated Code

- **What it captures:** Where code generators place output and whether it's version-controlled.
- **How to populate:** If the project uses code generation (SBE, protobuf, etc.), specify the output directory, which build phase triggers generation, and whether the output is gitignored. Standard approach: "Generated sources go to `target/generated-sources/{generator}/` and are gitignored. They are regenerated on every build." When the generator's output directory is configurable, recommend the standard: "SBE generates to `target/generated-sources/sbe/` by default. I recommend keeping this default — it's the convention and IDEs auto-detect it."
- **Completeness check:** Every code generator from the tech stack has its output location documented.

### Section 6: Configuration Files

- **What it captures:** Location and purpose of configuration files.
- **How to populate:** List each configuration file, where it lives, and what it configures. Standard approach: application config in the app module's resources, logging config alongside it, schema files in the relevant module. When there are environment-specific configs, document the naming convention: "Spring Boot profiles use `application-{profile}.yml` — `application-dev.yml` for development, `application-prod.yml` for production."
- **Completeness check:** Every configuration file type (application, logging, schema, test config) has a location specified.

### Section 7: Documentation Files

- **What it captures:** Where documentation lives in the project.
- **How to populate:** This is already defined by the project's documentation structure. Simply reference it. Minimal decision-making needed.
- **Completeness check:** Documentation directory paths match the actual project structure.

## 5. Quality Criteria

- [ ] Every module from the module graph has a directory in the top-level tree
- [ ] Module source layout follows the build tool's standard convention
- [ ] Package organization covers every module with base package and internal package
- [ ] File naming conventions cover all file types (source, test, config, generated)
- [ ] Generated code locations are specified with gitignore status
- [ ] Configuration files have locations and purposes documented
- [ ] The layout is consistent with the tech stack and build tool

## 6. Common Pitfalls

- **Deviating from standard layouts:** Custom directory structures confuse developers and break IDE auto-detection. Use the build tool's standard layout unless there's a compelling reason to deviate.
- **Missing generated code documentation:** If the project uses code generation, developers need to know where generated files appear and that they shouldn't edit them.
- **Inconsistent package depth:** If one module uses `com.soliscode.market.matching` and another uses `com.soliscode.market.session.internal.handler`, the depth is inconsistent. Keep package structures parallel across modules.
- **Forgetting test resources:** Test fixtures, test configuration, and test data files need locations specified. They often get placed inconsistently if not documented.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Where to place generated files | Sections 3, 4, 5 |
| Module design agents | Package paths for class placement | Section 3 |
| Build-and-ci agent | Source and resource directories for build configuration | Sections 2, 5, 6 |
| Test infrastructure agent | Test source and fixture locations | Sections 2, 4, 6 |
| Developers | Navigation and file placement guide | All sections |
