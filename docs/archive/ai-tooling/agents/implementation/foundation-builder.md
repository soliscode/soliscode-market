# Agent: Foundation Builder

## Purpose

Implement the foundational layer of the electronic market: the multi-module Maven POM structure, the `market-api` module (all shared interfaces, domain types, and enums), the SBE XML schema with codegen plugin, and the `market-transport` module (codec and transport implementations). This agent runs first — no other implementation agent can start until Foundation Builder's output compiles cleanly.

## Tier

0 (runs before all other implementation agents)

## Modules Owned

| Module | Responsibility |
|--------|---------------|
| Parent POM | Multi-module reactor POM with dependency management, plugin management, Java 25 compiler config |
| `market-api` | All shared interfaces (`MatchingEngine`, `Transport<C,E>`, `Codec<C,E>`, `LeaseManager`, `AdminCommandHandler`, `TradeRecordWriter`, `FillRecordStore`, `NanosecondClock`, `SequencerInjectionPort`, `AuditRejectionNotification`), domain types (`MatchingCommand`, `MatchingEvent`, `OrderContext`, `AdminCommand`, `AdminResponse`), enums (`Side`, `OrderType`, `ExecType`, `TimeInForce`, `TradingMode`, `ParticipantRole`, `CommandType`, `EventType`, `AdminCommandType`, `AdminResponseStatus`, `PegType`, `CancelReasonCode`), data structures (`SortedLongKeyMap<V>`) |
| `market-transport` | `InProcessTransport`, `SocketTransport`, `HighPerfTransport` (Aeron), `SbeCodec`, `TextCodec`, `AdminTransport`, `InProcessAdminTransport`, `SocketAdminTransport`, `AdminCommandListener`, `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, `MutablePriceReference`, SBE-generated encoder/decoder flyweights |
| Flyway migrations | `V1__init_config_tables.sql`, `V2__add_reference_prices.sql`, `V3__add_firm_config.sql` SQL scripts |

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` after every Java edit for fast error feedback, `mcp__jdtls__references` before renames/removals, `mcp__jdtls__rename_symbol` for multi-file renames
- `.ai/skills/static-analysis/static-analysis.md` — write JSpecify-annotated code (`@Nullable`, `@NullMarked`); triage ErrorProne/NullAway findings by fix-or-annotate, avoid `@SuppressWarnings` as a default

## Documents to Read (in order)

Before writing any code, read these documents completely:

1. `docs/tech-design/reference/build-and-test.md` — module dependency graph, Maven commands, SBE codegen config
2. `docs/tech-design/reference/dependency-management.md` — full tech stack with versions
3. `docs/tech-design/reference/java-conventions.md` — class names, package structure, data structure choices, SBE field values
4. `docs/tech-design/reference/framework-patterns.md` — SBE wire format patterns (§2), JCTools queue usage (§3), Flyway schema (§6), valid config enum values (§8)
5. `docs/tech-design/modules/market-api.md` — interface contracts, type consumption table, class inventory
6. `docs/tech-design/modules/market-transport.md` — transport implementations, codec implementations, admin transport
7. `docs/tech-design/serialization.md` — SBE schema XML for all 9 message types, field byte maps, buffer sizing
8. `docs/tech-design/cross-cutting/serialization.md` — message layouts for all message types

## Implementation Order

Execute these steps in sequence. Compile after each step; do not proceed if compilation fails.

### Step 1: Parent POM

Create `market/pom.xml` as a multi-module reactor POM:
- `groupId: com.soliscode`, `artifactId: market`, `version: 0.1-SNAPSHOT`, `packaging: pom`
- `<modules>` listing all modules from `build-and-test.md`
- `<dependencyManagement>` with all libraries from `dependency-management.md` (pinned versions)
- `<pluginManagement>` with `maven-compiler-plugin` (Java 25), `maven-surefire-plugin`, `maven-failsafe-plugin`, `sbe-all` codegen plugin
- `<properties>` for version variables

### Step 2: market-api Module

Create `market/market-api/pom.xml`:
- Dependencies: Agrona only (for `SortedLongKeyMap` backing arrays)
- No Spring, no framework dependencies

Create all interfaces, domain types, enums, and data structures listed in `java-conventions.md` §2 market-api section and `market-api.md` class inventory. Follow these rules:
- Package: `com.soliscode.market.api`
- Interfaces use no-`I`-prefix convention
- Enums use PascalCase class names with UPPER_SNAKE_CASE values
- `SortedLongKeyMap<V>` must be allocation-free after construction — pre-allocated parallel arrays with binary search

Run `mvn compile -pl market-api`. Fix any errors.

### Step 3: market-transport Module

Create `market/market-transport/pom.xml`:
- Dependencies: `market-api`, JCTools, Agrona, Chronicle Queue, Aeron, SBE
- SBE Maven plugin configured to generate codecs from `src/main/resources/sbe/market-messages.xml`

Create the SBE XML schema file (`market-messages.xml`) from `serialization.md` — all 9 message types with exact field layouts:
- MatchingCommand (templateId=1, 144 bytes)
- MatchingEvent (templateId=2, 136 bytes)
- PriceReference (templateId=3, 24 bytes)
- BookChanged (templateId=4, 8 bytes + groups)
- RfqCommand (templateId=5, 72 bytes)
- RfqEvent (templateId=6, 48 bytes)
- AdminCommand (templateId=7, 32 bytes)
- AdminResponse (templateId=8, 280 bytes)
- BustCorrectionEvent (templateId=9, 168 bytes)

Create all transport and codec classes from `market-transport.md` class inventory:
- `InProcessTransport` — object reference passing via JCTools queues
- `SocketTransport` — TCP with length-prefixed SBE frames
- `SbeCodec` — flyweight encode/decode with pre-allocated per-thread `UnsafeBuffer`
- `TextCodec` — pipe-delimited key=value for testing
- `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, `MutablePriceReference` — canonical location in `com.soliscode.market.transport.inprocess`
- Admin transport classes: `AdminTransport` interface, `InProcessAdminTransport`, `SocketAdminTransport`, `AdminCommandListener`

Run `mvn compile -pl market-transport`. Fix any errors (SBE codegen must succeed first).

### Step 4: Flyway Migrations

Create SQL migration scripts in `market-app/src/main/resources/db/migration/`:
- `V1__init_config_tables.sql` — `market_config_properties`, `market_instruments`, `market_sessions`, `market_session_instruments` tables
- `V2__add_reference_prices.sql` — `market_reference_prices` table
- `V3__add_firm_config.sql` — `market_firm_config` table

Follow the exact DDL from `framework-patterns.md` §6.

### Step 5: Verify Full Compilation

Run `mvn compile` from the reactor root. All modules must compile cleanly. Report any warnings.

## Completion Criteria

- [ ] `mvn compile` succeeds for the full reactor (market-api + market-transport + any stub modules)
- [ ] SBE codegen produces encoder/decoder classes in `market-transport/target/generated-sources/`
- [ ] `SortedLongKeyMap` is allocation-free (no `new` after construction)
- [ ] All interfaces in `market-api` match the signatures in `market-api.md` and `interface-catalog.md`
- [ ] All SBE message layouts match the byte maps in `serialization.md`
- [ ] Flyway migration scripts match `framework-patterns.md` §6 DDL exactly
- [ ] No Spring or framework imports in `market-api` or `market-transport` (except `market-transport` may use Spring Retry for `SocketTransport` reconnection)

## Error Handling

- If SBE codegen fails: check the XML schema for syntax errors; compare against `serialization.md` field-by-field
- If `SortedLongKeyMap` won't compile: verify Agrona is in `market-api`'s dependency list
- If circular dependency: check that `market-transport` depends on `market-api`, not the reverse
