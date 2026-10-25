# docs/tech-design/reference/

Cross-cutting Java implementation reference material. These files define conventions, build configuration, tech stack, and framework patterns that apply across all modules and features.

| File | Contents |
|------|----------|
| [java-conventions.md](java-conventions.md) | All Java class names by Maven module, data structure choices, SBE enum field values |
| [build-and-test.md](build-and-test.md) | Maven commands, module dependency graph, SBE codegen, config YAML examples |
| [venue-clock.md](venue-clock.md) | The venue clock (T-0218): custom clock properties (start / offset, speed factor, anchor), what follows it and what stays on real time, the `NoDirectWallClock` build rule, the time-read inventory, and the system-test clock |
| [dependency-management.md](dependency-management.md) | Full tech stack table and rationale |
| [framework-patterns.md](framework-patterns.md) | Spring Boot patterns, SBE/JCTools/Agrona usage, Flyway schema, Micrometer setup |
| [static-analysis.md](static-analysis.md) | ErrorProne, NullAway and JSpecify: scope, running the checks, acting on a finding, adding a module |
| [system-test-execution-model.md](system-test-execution-model.md) | Parallel-fork system-test execution: supported CI invocation, member-ID lease pool, idle-poller backoff, rerun backstop |
