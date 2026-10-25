# HOWTO: Build and CI

> Guide for the agent responsible for populating [build-and-ci.md](build-and-ci.md).

---

## 1. Purpose

Documents the build commands, module dependency graph, code generation pipeline, CI stages, and local development setup. This is the operational reference for building, testing, and running the project.

**Consumers:** Developers use this for daily build and test commands. CI/CD pipeline configuration is derived from the CI Pipeline section. Code generation agents use the code generation section to understand the build pipeline. The dependency management agent uses the module graph for dependency analysis.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Tech stack | `tech/reference/tech-stack.md` | Build tool and code generators |
| Building block view | `system/building-block-view.md` | Component dependencies to map to module graph |
| Project layout | `tech/reference/project-layout.md` | Directory structure for build paths |
| Module designs | `tech/modules/*/module-design.md` | Module dependencies |
| Human designer | Conversation | CI pipeline preferences, deployment targets |

## 3. Process

1. **Document build commands.** Derive from the build tool in the tech stack. Standard commands: compile, test, package, clean. Include module-specific commands if needed.
2. **Build the module graph.** Derive from module designs and the building block view. Create a Mermaid diagram showing dependency arrows and a table with descriptions.
3. **Document code generation.** If the project uses code generators, document the input, output, and build phase for each.
4. **Define the CI pipeline.** Propose standard stages for the build tool ecosystem. Keep it simple — most projects need build, test, and lint stages.
5. **Document local development setup.** List the prerequisites and steps to get a development environment running from a fresh checkout.

**When to involve the human designer:** Build commands and module graphs are derivable — present them as settled. CI pipeline details may need human input for deployment targets, but propose standard stages first. Never ask "What CI tool should we use?" — propose the most common option for the ecosystem and ask if they have a preference.

**How to present decisions:** "For CI, the standard Maven project pipeline has three stages: (1) Build — `mvn compile` to verify compilation; (2) Test — `mvn test` to run all tests; (3) Package — `mvn package` to create the distributable JAR. Most Java projects add a lint stage with Checkstyle or SpotBugs. I recommend adding SpotBugs for static analysis since it catches common bugs without style nitpicking. For the CI platform, GitHub Actions is the most common choice for GitHub-hosted projects. Do you have a preference for CI platform?"

## 4. Section-by-Section Guidance

### Section 1: Build Commands

- **What it captures:** Every build command a developer needs, with its purpose.
- **How to populate:** Derive from the build tool. For Maven: `mvn compile`, `mvn test`, `mvn package`, `mvn clean`. Add module-specific commands if needed: `mvn test -pl module-matching` to test a single module. Include commands for running single test classes and methods. These are entirely determined by the build tool — present as reference, no decisions needed.
- **Completeness check:** Commands cover compile, test (all and single), package, clean, and run. A developer can perform all common operations from this table.

### Section 2: Module Graph

- **What it captures:** Dependency relationships between build modules, visualized and tabulated.
- **How to populate:** Derive from module designs. The Mermaid diagram shows modules as nodes and compile-time dependencies as arrows. The table adds a description column. Dependency arrows should match the building block view's isolation rules. When a dependency seems necessary but violates isolation rules, flag it: "The matching module needs access to codec types, but the building block view forbids this dependency. I recommend adding a codec interface to the API module that the matching module can depend on, with the implementation injected by the app module."
- **Completeness check:** Every module from the project layout appears in the graph. Dependency arrows are consistent with module design dependency sections. No forbidden dependencies exist.

### Section 3: Code Generation

- **What it captures:** Each code generator with its input, output, and build phase.
- **How to populate:** Derive from the tech stack (which generators are used) and project layout (where output goes). For each generator, specify: the schema/input file, the generated output (classes, files), and when in the build lifecycle it runs. When the build phase is configurable, recommend the standard: "SBE codegen runs in the `generate-sources` phase, which is the Maven convention for code generators. This ensures generated sources are available before compilation."
- **Completeness check:** Every code generator from the tech stack has an entry. Input and output paths match the project layout.

### Section 4: CI Pipeline

- **What it captures:** CI stages with commands and purposes.
- **How to populate:** Propose standard stages for the ecosystem. Most projects need: build (compile), test (run tests), lint/analysis (static analysis). For deployment-oriented projects, add: package and deploy stages. When the team doesn't have a CI platform yet, recommend: "GitHub Actions is the most common CI platform for GitHub-hosted projects and has excellent Maven support. I recommend it unless you have an existing CI infrastructure. The workflow file would live at `.github/workflows/build.yml`."
- **Completeness check:** At minimum, build and test stages are defined. Commands are executable as-is.

### Section 5: Local Development

- **What it captures:** Setup steps for a new developer.
- **How to populate:** List prerequisites (JDK version, build tool version) and setup steps in order. Include IDE-specific notes if relevant. Keep it concise — a developer should be able to go from fresh checkout to running tests in under 10 minutes. When there are optional tools, mark them as such: "Optional: Install `jenv` for JDK version management."
- **Completeness check:** A new developer can follow these steps and successfully build and test the project. Prerequisites are specific (exact versions).

## 5. Quality Criteria

- [ ] Build commands cover all common developer operations
- [ ] Module graph matches module designs and respects isolation rules
- [ ] Code generation entries cover all generators from the tech stack
- [ ] CI pipeline has at minimum build and test stages
- [ ] Local development setup is complete enough for a new developer
- [ ] All commands are executable as-is (no placeholders)
- [ ] Module graph Mermaid diagram and table are consistent

## 6. Common Pitfalls

- **Incomplete commands:** Listing `mvn test` but not `mvn test -Dtest=ClassName` leaves developers guessing how to run a single test.
- **Module graph inconsistency:** The Mermaid diagram and the table must agree. If the diagram shows module A depending on module B, the table must show that too.
- **Missing code generation documentation:** If developers need to run code generation manually (e.g., after schema changes), document the command. Don't assume everyone knows the build lifecycle.
- **Over-complicated CI:** Start with the simplest viable pipeline. Add stages as needed. A 10-stage CI pipeline for a project that hasn't written code yet is premature.
- **Stale local development instructions:** These go stale fast. Note the date they were last verified.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Developers | Daily build and test commands | Sections 1, 5 |
| CI/CD configuration | Pipeline stages and commands | Section 4 |
| Dependency management agent | Module dependency graph | Section 2 |
| Code generation agents | Build phase and output locations | Section 3 |
| New team members | Setup and onboarding | Section 5 |
