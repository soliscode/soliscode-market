# jdtls tools (jdtls-lsp plugin)

Install the first-party `jdtls-lsp` plugin once per workspace (requires `jdtls` on `$PATH`):

```
/plugin install jdtls-lsp@claude-plugins-official
```

The plugin exposes a single `LSP` tool with an `operation` parameter that dispatches to the underlying Eclipse JDT Language Server operation. Prefer it over `Grep` whenever the question is semantic (types, callers, implementations, call graphs) rather than textual — the answer is authoritative and avoids false matches in comments, strings, and unrelated files.

## Tool shape

All invocations use the `LSP` tool name. The parameters are:

- `operation` — one of the operations listed below.
- `filePath` — absolute or workspace-relative path.
- `line` — **1-based** line number (as shown in the editor).
- `character` — **1-based** character offset (as shown in the editor).

Exception: `workspaceSymbol` ignores `filePath`/`line`/`character` and instead expects the query string in the position-field conventions of your client. If you need to find something by name with no file context, `workspaceSymbol` is the operation to use.

## Operations

| Operation | Use when |
|-----------|----------|
| `workspaceSymbol` | Find a class, interface, or top-level method by name across the workspace. Replaces hand-rolled `Grep "class Foo"` for Java symbol lookup. |
| `goToDefinition` | At a known use-site, jump to the declaration. |
| `findReferences` | Enumerate every caller/usage of a symbol. **Mandatory** before renaming or removing any public/package-private symbol. |
| `hover` | Resolve a symbol's type, Javadoc, or method signature at a specific position. |
| `documentSymbol` | List all top-level symbols in a single file — useful for skimming structure. |
| `goToImplementation` | Find implementations of an interface or abstract method. |
| `prepareCallHierarchy` | Get the call-hierarchy item for a function/method at a position. |
| `incomingCalls` | Walk the call graph backwards: who calls this function? |
| `outgoingCalls` | Walk the call graph forwards: what does this function call? |

## Workflow guidelines

- **Before deleting or renaming** any public class, method, or field, run `findReferences` to understand the blast radius.
- **Prefer `workspaceSymbol` over `Grep`** when finding a Java symbol by name. `Grep` will match comments and strings too, and misses inherited members.
- **Use `hover` instead of reading the whole file** when the question is "what's the signature / what does this annotation resolve to" — `hover` returns the resolved type, not just the textual declaration.
- **Call-graph navigation** (`incomingCalls` / `outgoingCalls`) is the fastest way to understand how a class is wired before refactoring it.

## Gaps — what the plugin does NOT cover

The old `mcp-language-server`-driven MCP setup exposed two operations the plugin does not:

- **No diagnostics operation.** For post-edit compile feedback, fall back to `mvn -pl <module> compile -P '!error-prone' -q` (fast when the module has no other source changes) or rely on the IDE's inline diagnostics. The IDE's own jdtls (from the Redhat Java extension) gives you real-time errors inside VS Code.
- **No rename operation.** Use `findReferences` to enumerate every caller, then apply `Edit` (with `replace_all` when the identifier is unique in the file) to each file. For an identifier that appears in many files, confirm each site before editing — this is the hand-rolled equivalent of the workspace-aware rename.

## When jdtls is not helpful

- Generated sources that jdtls has not indexed yet (e.g., SBE output immediately after codegen) — run `mvn compile` first so the generated classes are on the classpath.
- Cross-language concerns (YAML config, Flyway SQL migrations, Maven POMs).
- Purely textual searches that aren't about Java symbols — use `Grep`.

## Historical note

An earlier setup used `mcp-language-server` (a Go wrapper) to drive jdtls over MCP. That wrapper mismanaged the LSP lifecycle and corrupted its workspace cache on every initialization — missing module index files, binary garbage in the Eclipse `.safetable` master file, `NumberFormatException` on every periodic save. The `jdtls-lsp` plugin uses Claude Code's native LSP plumbing instead and avoids those bugs. Do not re-introduce the old MCP-server approach; [.mcp.json](../../../.mcp.json) has been cleared.
