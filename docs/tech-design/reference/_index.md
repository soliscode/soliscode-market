# docs/tech-design/reference/

Cross-cutting Java implementation reference material. These files define conventions, build configuration, tech stack, and framework patterns that apply across all modules and features.

| File | Contents |
|------|----------|
| [java-conventions.md](java-conventions.md) | All Java class names by Maven module, data structure choices, SBE enum field values |
| [build-and-test.md](build-and-test.md) | Maven commands, module dependency graph, SBE codegen, config YAML examples |
| [dependency-management.md](dependency-management.md) | Full tech stack table and rationale |
| [framework-patterns.md](framework-patterns.md) | Spring Boot patterns, SBE/JCTools/Agrona usage, Flyway schema, Micrometer setup |
| [system-test-execution-model.md](system-test-execution-model.md) | Parallel-fork system-test execution: supported CI invocation, member-ID lease pool, idle-poller backoff, rerun backstop |
