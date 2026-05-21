# {Project Name} — Coding Conventions

> Language-specific patterns, naming, and style.

---

## 1. Naming Conventions

| Element | Convention | Example |
|---------|-----------|---------|
| Classes | {e.g., PascalCase} | {Example} |
| Methods | {e.g., camelCase} | {Example} |
| Constants | {e.g., UPPER_SNAKE} | {Example} |
| Packages/Modules | {e.g., lowercase dot-separated} | {Example} |

## 2. Class Organization by Module

<!-- Map logical components to concrete class names and module locations. -->

| Module | Class | Responsibility |
|--------|-------|---------------|
| {module} | {ClassName} | {What it does} |

## 3. Data Structure Conventions

| Use Case | Structure | Rationale |
|----------|-----------|-----------|
| {e.g., Price-level map} | {e.g., SortedLongKeyMap} | {Why this over alternatives} |

## 4. Error Handling

- {Convention 1, e.g., "Use unchecked exceptions for programming errors"}
- {Convention 2, e.g., "Return error codes on the hot path, never throw"}

## 5. Code Style

- {Style rule 1, e.g., "No wildcard imports"}
- {Style rule 2, e.g., "Max line length: 120 characters"}

## 6. Documentation Standards

- {Rule 1, e.g., "Public API methods require Javadoc"}
- {Rule 2, e.g., "Internal methods: document only when non-obvious"}
