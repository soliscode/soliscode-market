# {Project Name} — Project Layout

> Directory structure, file placement conventions, and package organization.

---

## 1. Top-Level Directory Tree

```
{project-root}/
  {module-a}/
    src/
      main/{lang}/...
      test/{lang}/...
    {build file}
  {module-b}/
    src/
      main/{lang}/...
      test/{lang}/...
    {build file}
  {root build file}
  docs/
  config/
```

## 2. Module Source Layout

<!-- Standard layout within each module. -->

| Directory | Contents |
|-----------|----------|
| `src/main/{lang}/{base-package}/{module}/` | Production source code |
| `src/main/resources/` | Configuration files, schemas |
| `src/test/{lang}/{base-package}/{module}/` | Test source code |
| `src/test/resources/` | Test fixtures, test configuration |

## 3. Package / Namespace Organization

| Package / Namespace | Contents | Example |
|---------------------|----------|---------|
| `{base}.{module}` | Module root — public API | {e.g., `com.example.matching`} |
| `{base}.{module}.internal` | Internal implementation | {e.g., `com.example.matching.internal`} |

## 4. File Naming Conventions

| File Type | Convention | Example |
|-----------|-----------|---------|
| {e.g., Interface} | {e.g., PascalCase, no prefix} | {e.g., `OrderBook.java`} |
| {e.g., Implementation} | {e.g., PascalCase, descriptive} | {e.g., `ClobOrderBook.java`} |
| {e.g., Test} | {e.g., ClassNameTest} | {e.g., `ClobOrderBookTest.java`} |
| {e.g., Configuration} | {e.g., kebab-case YAML} | {e.g., `application-dev.yml`} |

## 5. Generated Code

| Generator | Output Directory | Gitignored? |
|-----------|-----------------|-------------|
| {e.g., SBE compiler} | {e.g., `target/generated-sources/sbe/`} | {Yes / No} |

## 6. Configuration Files

| File | Location | Purpose |
|------|----------|---------|
| {e.g., application.yml} | {e.g., `module-app/src/main/resources/`} | {Main configuration} |
| {e.g., logback.xml} | {e.g., `module-app/src/main/resources/`} | {Logging configuration} |

## 7. Documentation Files

| Directory | Contents |
|-----------|----------|
| `docs/system-design/system/` | System (tech-neutral) design |
| `docs/system-design/tech/` | Implementation (tech-aware) design |
| `docs/system-design/plan/` | Implementation planning and progress |
