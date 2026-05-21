# {Project Name} — Build and CI

> Build commands, module graph, and CI pipeline.

---

## 1. Build Commands

| Command | Purpose |
|---------|---------|
| {e.g., `mvn compile`} | {Compile all modules} |
| {e.g., `mvn test`} | {Run all tests} |
| {e.g., `mvn package`} | {Build distributable artifact} |
| {e.g., `mvn clean`} | {Remove build artifacts} |

## 2. Module Graph

<!-- Dependency graph of build modules. -->

```mermaid
graph TD
    api["module-api"]
    core["module-core"]
    app["module-app"]
    core --> api
    app --> core
    app --> api
```

| Module | Depends On | Description |
|--------|-----------|-------------|
| {module-api} | (none) | {Shared types and interfaces} |
| {module-core} | module-api | {Core logic} |
| {module-app} | module-api, module-core | {Application entry point, DI wiring} |

## 3. Code Generation

<!-- If any code is generated (e.g., schema compilers, serialization codegen). -->

| Generator | Input | Output | When |
|-----------|-------|--------|------|
| {e.g., SBE compiler} | {schema file} | {generated classes} | {Maven phase} |

## 4. CI Pipeline

| Stage | Command | Purpose |
|-------|---------|---------|
| Build | {command} | {Compile and package} |
| Test | {command} | {Run test suite} |
| Lint | {command} | {Static analysis} |

## 5. Local Development

- {Setup step 1, e.g., "Install JDK 25"}
- {Setup step 2, e.g., "Run `mvn compile` to generate SBE sources"}
