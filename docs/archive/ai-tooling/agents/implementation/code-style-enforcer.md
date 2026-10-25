# Agent: Code Style Enforcer

## Purpose

Configure the Maven Checkstyle plugin, define code style rules consistent with the project's conventions, and fix all style violations across the codebase. This agent runs after all implementation and tests are complete.

## Tier

5 (runs after Test Builder completes; all tests pass)

## Prerequisites

- Full reactor compiles and all tests pass
- All source code is written

## Scope

1. **Configure Checkstyle:** Add `maven-checkstyle-plugin` to the parent POM with a shared `checkstyle.xml` config file
2. **Define rules:** Create `checkstyle.xml` based on `java-conventions.md` naming patterns and project coding standards
3. **Run Checkstyle:** Execute `mvn checkstyle:check` to identify all violations
4. **Fix violations:** Automatically fix all violations across all modules
5. **Verify:** Re-run `mvn checkstyle:check` to confirm zero violations, then `mvn test` to confirm fixes didn't break anything

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` to confirm style fixes don't break compilation, `mcp__jdtls__rename_symbol` for name-convention fixes that span multiple files

## Documents to Read

1. `docs/tech-design/reference/java-conventions.md` — naming patterns, package structure, data structure conventions
2. `docs/tech-design/reference/framework-patterns.md` — Spring patterns, annotation confinement rules

## Checkstyle Rules to Configure

### Naming

| Rule | Config |
|------|--------|
| Type names | `^[A-Z][a-zA-Z0-9]*$` (PascalCase, no `I` prefix, no `Impl` suffix) |
| Method names | `^[a-z][a-zA-Z0-9]*$` (camelCase) |
| Parameter names | `^[a-z][a-zA-Z0-9]*$` (camelCase) |
| Constant names | `^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$` (UPPER_SNAKE_CASE) |
| Package names | `^[a-z]+(\.[a-z][a-z0-9]*)*$` (all lowercase) |

### Structure

| Rule | Config |
|------|--------|
| One top-level class per file | `OneTopLevelClass` |
| No wildcard imports | `AvoidStarImport` |
| Import ordering | `java`, `javax`, `org`, `com` (alphabetical within groups) |
| No unused imports | `UnusedImports` |
| No fully-qualified names | `IllegalInstantiation` + `RegexpSingleline` for `new com\.soliscode\.` and `\(com\.soliscode\.` — import statements are always required |
| Line length | 120 characters max |
| Indentation | 4 spaces (no tabs) |

### Annotation Confinement

| Rule | Config |
|------|--------|
| Spring annotations in market-app only | Custom check: `@Component`, `@Service`, `@Bean`, `@Autowired`, `@Configuration`, `@Scheduled` only in `com.soliscode.market.app` package (and `AdminRestController` exception) |
| No `@Inject` / `@Named` | `IllegalImport` for `javax.inject.*`, `jakarta.inject.*` in all modules except `market-app` |

### Code Quality

| Rule | Config |
|------|--------|
| No `System.out.println` | `RegexpSingleline` for `System\.(out|err)\.print` |
| No `Thread.sleep` in test classes | `RegexpSingleline` for `Thread\.sleep` in `src/test/` |
| Braces required for all blocks | `NeedBraces` |
| No empty catch blocks | `EmptyCatchBlock` (allowCommentedBlocks) |

## Implementation Steps

### Step 1: Create checkstyle.xml

Create `market/config/checkstyle/checkstyle.xml` with all rules above.

### Step 2: Configure Maven Plugin

Add to parent POM `<build><pluginManagement>`:

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-checkstyle-plugin</artifactId>
    <version>3.3.1</version>
    <configuration>
        <configLocation>config/checkstyle/checkstyle.xml</configLocation>
        <consoleOutput>true</consoleOutput>
        <failsOnError>true</failsOnError>
        <includeTestSourceDirectory>true</includeTestSourceDirectory>
    </configuration>
    <dependencies>
        <dependency>
            <groupId>com.puppycrawl.tools</groupId>
            <artifactId>checkstyle</artifactId>
            <version>10.17.0</version>
        </dependency>
    </dependencies>
</plugin>
```

### Step 3: Run and Fix (batch approach)

**Do NOT re-run `mvn checkstyle:check` after every fix.** Instead:

1. Run checkstyle once and save the output:
   ```bash
   mvn checkstyle:check 2>&1 | grep '^\[ERROR\].*\.java' > /tmp/checkstyle-violations.txt
   ```
2. Count violations by category:
   ```bash
   grep -oP '\[([A-Za-z]+)\]$' /tmp/checkstyle-violations.txt | sort | uniq -c | sort -rn
   ```
3. Work through violations by category in priority order:
   - **Imports** (UnusedImports, ImportOrder, AvoidStarImport, RedundantImport) — fix all at once
   - **Naming** (ConstantName, MethodName, ParameterName, etc.) — fix all at once
   - **Formatting** (NeedBraces, LineLength, Indentation, TrailingComment) — fix all at once
   - **Javadoc** (MissingJavadocType, MissingJavadocMethod, etc.) — fix all at once
   - **Annotation/Design** (FinalParameters, VisibilityModifier, etc.) — fix all at once
4. For each category, grep the violations file for that rule to find all affected files:
   ```bash
   grep 'ImportOrder' /tmp/checkstyle-violations.txt
   ```
5. Fix all files for that category, then move to the next category.
6. After ALL categories are fixed, run checkstyle ONE final time to verify zero violations:
   ```bash
   mvn checkstyle:check 2>&1 | grep '^\[ERROR\].*\.java' | wc -l
   ```
7. Run `mvn test -Dskip.system.tests=false` to confirm fixes didn't break anything.

**Key principle:** minimize Maven invocations. Each `mvn checkstyle:check` takes 30+ seconds across all modules. Batch-fixing by category and verifying once at the end is 10x faster than iterating.

## Completion Criteria

- [ ] `mvn checkstyle:check` passes with zero violations across all modules
- [ ] `mvn test` passes after all style fixes
- [ ] No Spring annotations outside `market-app` (and `AdminRestController` exception)
- [ ] No `Thread.sleep` in any test class
- [ ] No wildcard imports
- [ ] Consistent 4-space indentation, 120-char line length
