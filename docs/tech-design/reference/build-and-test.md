# Electronic Market — Build and CI

> Maven commands, module graph, and test execution guide. For class locations, see [java-conventions.md](java-conventions.md). For dependency versions, see [dependency-management.md](dependency-management.md).

---

## 1. Build Commands

All commands run from `market/`:

| Command | Purpose |
|---------|---------|
| `mvn compile` | Compile all modules |
| `mvn package` | Package (creates target/*.jar per module) |
| `mvn exec:java -Dexec.mainClass="com.soliscode.MarketApplication"` | Run the application |
| `mvn clean` | Clean build artifacts |
| `mvn test` | Run all tests |
| `mvn test -Dtest=ClobMatchingEngineTest` | Run a single test class |
| `mvn test -Dtest=ClobMatchingEngineTest#priceTimePriority` | Run a single test method |
| `java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10` | Run JMH benchmarks (after `mvn package`) |

### Full clean build — nothing skipped (T-0163)

A plain, **unparameterised** `mvn clean install` is the single command that
proves the whole project is clean end-to-end. With no `-D` flags it runs
**every** quality stage:

- all unit tests **and** the `market-system-tests` suite (`skip.system.tests`
  defaults to `false`);
- JaCoCo — coverage agent, report, **and** the per-module line-coverage *check*
  (`jacoco.check.skip` defaults to `false`);
- Javadoc, gated at `doclint=all` + `failOnWarnings=true` (the parent's
  `javadoc-no-fork` execution at `verify`), generated packages included;
- Checkstyle (the parent's rules and market's `market-rules`, main and test code),
  ErrorProne / NullAway (every warning is an error), the enforcer and the licence
  gate, all from the parent ("The parent build", below);
- the test of market's Checkstyle rules (`config/checkstyle/rules-it`, run by the
  root's invoker execution at `integration-test`);
- **OWASP Dependency-Check** (T-0165) — scans the dependency tree for known CVEs,
  bound to `verify` (runs once over the reactor via the `aggregate` goal,
  `failBuildOnCVSS=7` → fails on High/Critical). Needs an **NVD API key** in env
  `NVD_API_KEY`; the CVE database is cached under
  `~/.m2/repository/org/owasp/dependency-check-data/` between runs (first run is
  slow while it populates). Suppressions: `config/owasp/dependency-check-suppressions.xml`.

Expect ~15–25 min wall-clock (the system-test suite dominates; a cold NVD cache
adds several more on the first run). This is the authoritative pre-merge / CI build.

> Per-module JaCoCo floors (`jacoco.minimum.coverage`) are enforced
> **regression floors** of **line** coverage (the parent's counter), each the
> module's measured line coverage rounded down to two places when T-0371 moved
> market onto the parent, not aspirational targets. Every module with
> `src/main/java` sets one; the parent's enforcer fails a module that does not.

The parent fixes its gates, so `-Dcheckstyle.skip`, `-Dmaven.javadoc.skip`,
`-Denforcer.skip` and `-Derrorprone.severity` no longer do anything; the switches
that remain are `-DskipTests`, `-DskipITs`, `-Dskip.system.tests`, `-Djacoco.check.skip` and
`-Ddependency-check.skip`. Since parent 0.1.19 (T-0475) `-DskipTests` no longer skips the
integration tests: Failsafe 3.6.1 reads `skipITs` alone, so a command that runs no tests passes
both.

**Fast path — opt OUT of the slow/strict stages explicitly.** The speed
shortcuts are now *flags you pass*, not defaults:

| Goal | Command | Drops |
|------|---------|-------|
| Quick gated install (compile, Checkstyle, ErrorProne, Javadoc; no tests, architecture rules, coverage or CVE scan) | `mvn -DskipTests -DskipITs -Dskip.system.tests=true -Djacoco.check.skip=true -Ddependency-check.skip=true install` | tests, integration tests, architecture rules, system tests, coverage check, OWASP scan |
| Per-module unit iteration | `mvn -pl <module> test -Djacoco.check.skip=true` | coverage check, other modules |
| Every gate on the touched modules and their dependents (task close, T-0429) | `mvn -pl <modules> -amd verify -P soliscode-merge -Dskip.system.tests=true -Ddependency-check.skip=true` | upstream modules (read from `~/.m2`, so install them first or add `-am`), system tests, OWASP scan, the `release`-tagged integration tests; runs the architecture rules, the coverage check (line and per-method) and the untagged integration tests, which neither row above runs. The parent's merge category (0.1.19, T-0475) cannot install: it fails at `install` with nothing installed |

**Integration tests (`*IT`, parent 0.1.19, T-0475).** The parent's Failsafe execution,
`soliscode-integration-test`, runs every module's `**/*IT.java` after the unit tests, with
`soliscode.failsafe.argLine` (market sets it to the test JVMs' flags, `market.test.jvm.flags`,
without JaCoCo's agent: integration tests do not count for coverage). A JUnit tag says where
each runs: untagged in the merge category and in a plain `verify` or `install`;
`@Tag("release")` in a plain `verify` or `install` only, which in market's routine is
`release.sh`'s install (the ten ITs of market-marketdata, market-app and market-test-support,
by the user's decision of 2026-11-28); `@Tag("on-demand")` only with `-P soliscode-on-demand`, which runs every integration test, the `release` and on-demand ones too.
Modules keep their own switches on top: `skip.perf.tests`, `skip.soak.tests` and
`skip.container.tests` (each `true` by default) skip the parent's execution in their module.

> Note: `market-system-tests` binds its surefire `skipTests` to
> `${skip.system.tests}` (not the global `skipTests`), so the system suite
> runs even under `-DskipTests` unless you **also** pass
> `-Dskip.system.tests=true`.

### The parent build (T-0371)

The root POM's parent is `com.soliscode:soliscode-parent:0.1.19`, the shared build of the
SolisCode libraries (`~/dev/soliscode-parent`, released locally into `~/.m2`; its guide is
`docs/guide/`, and "What a child adds" in its `docs/design/reference/build-and-test.md` is the
reference). Each module's parent is still market's root. Market keeps its own `revision`.

**From the parent (0.1.19).** Java 25 (`maven.compiler.release`), every plugin version, the
managed versions of JUnit, AssertJ, JSpecify, commons-lang3, commons-math3, opentest4j and (since
0.1.10) JMH and `exec-maven-plugin`, which market names without a version, HdrHistogram
(0.1.12), jackson-databind 2.x (0.1.11; market sets `jackson.version` to 2.21.8, which vertx-core asks for, and imports the
`jackson-bom` at it ahead of Spring Boot's, so the Jackson 2 family stays one version), the
`<organization>` printed in the Javadoc footer, and
these gates, each fixed in the parent so that no `-D` switch or child property turns it off:

| Gate | Where | What |
|------|-------|------|
| Checkstyle (`soliscode-checkstyle`) | `validate`, modules with `src/main/java` or `src/test/java` | `soliscode/checkstyle.xml` from `soliscode-build-tools`, on main and test code; since 0.1.9 also `CyclomaticComplexity` at most 15 (each `case` counted), `NPathComplexity` at most 500 and `MethodLength` at most 200 lines; since 0.1.13 `CopyrightHeader`: each `.java` file starts with the block `/*`, ` * Copyright <year> <holder>` (one or more), ` * SPDX-License-Identifier: <id>`, ` */` (market's: `Copyright 2025 Evan Bergstrom`, `Apache-2.0`) |
| Architecture (`soliscode-architecture`, Surefire) | `prepare-package`, modules with main code (so `mvn test` does not run it, and `-DskipTests` skips it) | since 0.1.9: the ArchUnit rules of `com.soliscode:soliscode-architecture` on the module's main classes, generated packages left out: no package cycles; no `System.out`/`err`; no `java.util.logging`; no `new Throwable`, `Exception` or `RuntimeException`; no field injection; no Joda-Time; no foreign `internal` package; no test frameworks in main code outside a test package (`com.soliscode.market.test..`) |
| Enforcer (`soliscode-enforcer`) | `validate`, every module | Java 25+, Maven 3.9+, dependency convergence, no `system` scope, no duplicate classes; since 0.1.19 `requireUpperBoundDeps` (no dependency older than one asking for it, every scope), no `LATEST`, `RELEASE` or version range, and banned artifacts: `commons-logging`, Log4j 1.x, JUnit 4 and Vintage, Joda-Time, the `javax.*` EE APIs that moved to `jakarta.*` |
| Coverage minimum (`soliscode-coverage-minimum`) | `validate`, modules with main code | the module sets `jacoco.minimum.coverage` |
| Licences (`soliscode-license`) | `validate`, modules with Java | every dependency, every scope, under an OSI-approved licence; since 0.1.19 (`soliscode-license-shipped`) the `compile`, `runtime` and `system` ones under none of the 20 strong-copyleft licences (GPL, AGPL, OSL and others) |
| ErrorProne 2.52.0 + NullAway 0.14.3 (`default-compile`) | `compile`, modules with an empty `.errorprone` file | main code only; every warning fails the compile; NullAway at ERROR over `com.soliscode`, since 0.1.19 in JSpecify mode (generic type arguments and array contents too: `@Nullable T[]` for an array whose elements may be `null`, `Function<A, @Nullable B>`; Chronicle's `DocumentContext.wire()` is `@Nullable`) |
| Javadoc (`soliscode-javadoc`) | `verify` | doclint `all`, warnings fail, `protected` members and up, generated packages included but for JMH's `jmh_generated` |
| JaCoCo (`soliscode-prepare-agent`, `soliscode-coverage-report`, `soliscode-coverage-check`) | the agent at `initialize` in every module (it only sets `argLine`); the report and check at `verify`, modules with main code | BUNDLE **line** coverage at least `jacoco.minimum.coverage`, over every class but those in a package named `generated`, `artiogen` or `jmh_generated` (SBE, Artio and JMH output; the parent's `excludes`, 0.1.6); since 0.1.9 also each **method's missed complexity** (JaCoCo `COMPLEXITY`, `MISSEDCOUNT`) at most 3, in every module with main code, lambdas counted as methods; `-Djacoco.check.skip=true` skips the check alone |
| Surefire | `test` | runs `**/*Test.java` only, with the JUnit tree reporter |
| Failsafe 3.6.1 (`soliscode-integration-test`, since 0.1.19) | `integration-test`, `verify`, modules with `src/test/java` | `**/*IT.java` by tag (above); its `argLine` is `-Dsoliscode.failsafe=true ${soliscode.failsafe.argLine}`, and the coverage guard refuses `@{argLine}`, `${argLine}` or JaCoCo's agent in Failsafe's configuration |
| Gate guard (`soliscode-guard*`, enforcer) | `validate`, every module | fails the build, naming the gate, when market's own configuration or a property changes one: a gate plugin's version or dependencies, its phase, or a setting that narrows it (JaCoCo `includes`/`excludes`, Checkstyle suppressions, Javadoc package excludes, ErrorProne options that turn a check off, a Surefire `argLine` without `@{argLine}`). The parent's "What a child cannot change" has the full list. |

The parent also flattens the installed POMs (`${revision}` resolved) and needs
`.mvn/jvm.config` (its `--add-exports` / `--add-opens` lines), so the compiler runs ErrorProne
in Maven's own JVM, without forking.

**What market adds** (root `pom.xml` unless named):

| What | Why |
|------|-----|
| Dependency versions and BOMs (Netty, Log4j, Tomcat, Spring Boot, WebUI, gRPC, …), with `chronicle-core`, `guava` and `asm` managed to one version each | the parent's dependency convergence; each pin's comment gives the two versions it settles |
| `commons-logging` excluded from `spring-core` (one managed entry at Spring Boot's `spring-framework.version`) and from `kafka_2.13`, with `jcl-over-slf4j` at runtime in market-admin, -app, -orchestrator and -event-feed (T-0475, the user's decision of 2026-11-28); SLF4J, Jackson 2, protobuf, netty-tcnative, sbe-tool, Agrona and Log4j at the versions their users ask for | the enforcer's banned artifacts and `requireUpperBoundDeps` (parent 0.1.19) |
| `javax.annotation-api` excluded from `vertx-grpc`; JMH excluded from `artio-system-tests`; `log4j-slf4j2-impl` dropped from `market-perf-tests` and `market-container-tests` | the licence gate (no class uses the first two) and duplicate classes (two SLF4J bindings) |
| `market-rules` Checkstyle execution: `config/checkstyle/market-rules.xml` | market's own rules, beside the parent's: `NoDirectWallClock` (T-0218), layer isolation (`LayerIsolation*`: the main code of market-session, -matching, -rfq and -marketdata imports only market-api and its own packages), `NoSpringAnnotationsOutsideApp`, no `javax.inject`, `UniqueProperties` |
| `market-rules-it` invoker execution (root only, `integration-test`) | the rules' test: each build under `config/checkstyle/rules-it` breaks one rule and must fail on it (its `postbuild.groovy` checks), and `market-orchestrator` is a control that must pass |
| `ban-kafka-clients` enforcer execution | ADR 037 rule I-1 (`kafka.ban.skip` only in market-event-feed and the system tests) |
| OWASP `dependency-check` aggregate at `verify`, `failBuildOnCVSS=7`, `config/owasp/dependency-check-suppressions.xml` | the parent's check is advisory and on request only |
| compiler `parameters=true`; Spring Boot plugin (`includeOptional`); SBE tool | Spring 7 handler names (T-0193), the boot jars, the SBE codecs |
| `soliscode.failsafe.argLine`: the test JVMs' flags (`market.test.jvm.flags`, shared with `argLine`); Failsafe's own executions gone from admin-ui, -orchestrator, -perf-tests and -soak-tests, whose plugin-level configuration now applies to the parent's (T-0475) | the integration tests' JVM, without JaCoCo's agent; each `*IT` runs once |
| the `argLine` property: the test JVMs' flags | JaCoCo's agent is put in front of it; a module with more flags sets the property again or writes `<argLine>@{argLine} …</argLine>` (as market-system-tests does), never a plain `<argLine>`, which would drop the agent |
| `.errorprone` in every module with main code, `jacoco.minimum.coverage` in each | the parent's ErrorProne profile and coverage gate |

Generated code is checked by Javadoc like any other (it passes; JMH's `jmh_generated` is the
parent's one exception), left out of ErrorProne (the parent's `generated-sources` exclusion),
and left out of coverage by the parent (its `excludes`, which took the place of market's
T-0164 list). Hand-written code never goes in a package with one of those names: it would not
be measured. The gate guard refuses a child's own JaCoCo `includes`/`excludes`, so the
per-module exclusion of wiring classes in market-app, -session and -admin is gone, and those
floors are measured with the wiring classes in (T-0371).
The gates' executions have ids of the parent's own (`soliscode-…`), so an execution of a
common id in a module POM (`check`, `default-prepare-agent`) runs beside the gate and cannot
cancel or narrow it.

### System-test invocations (T-0154)

The full suite (~120 classes, 484 tests) requires an installed reactor first
(`mvn -DskipTests -DskipITs -Dskip.system.tests=true -Djacoco.check.skip=true install`). Two invocations exist —
pick by purpose:

| Mode | Command | When |
|------|---------|------|
| **Fast iteration** (~12 min) | `mvn -pl market-system-tests test -Dskip.system.tests=false -Djacoco.skip=true` | While iterating on a task. Drops the jacoco agent entirely (`-Djacoco.check.skip=true` alone only skips the coverage *check* — the agent still instruments all ~120 Spring boots). |
| **Full / pre-merge** | `mvn -pl market-system-tests test -Dskip.system.tests=false -Djacoco.check.skip=true` | Final verification before closing a task; produces coverage data. |

The suite runs across **4 forked JVMs** by default (verified equal results vs
2 forks at ~40% less wall-clock on the 12-core reference machine). Override on
weaker machines or in CI with `-Dsystem.tests.fork.count=N`.
`rerunFailingTestsCount=2` retries flaky tests automatically — a run is green
iff the final summary shows `Failures: 0, Errors: 0` (Flakes are reported
separately; the known residual flake families are tracked in T-0157 and
T-0123).

**Fork-affinity partition (T-0158).** Surefire runs ONLY the four
`ForkGroup1Suite`…`ForkGroup4Suite` classes (see the `includes` pattern in
`market-system-tests/pom.xml`); each suite lands in its own fork, so every
shared Spring context config boots once per run and its Artio engines live for
the fork's lifetime (between tests, state is reset via
`TestResetService.resetAll()` — never by context rebuild). Groups are
config-affine and time-balanced (~305 s each; the dominant topology-c-relay
family is split across groups 1+2 for balance). **When adding a test class,
add it to exactly one `ForkGroup*Suite`** — same group as its config family;
`ForkGroupMembershipTest` (group 4) fails the build if a class is in no group
or in two. Single-class runs (`-Dtest=Foo`) bypass the suites and still work.

**Kafka feed group (T-0197).** Groups 1–4 run with every `org.apache.kafka`
jar and `market-event-feed` excluded from the runtime classpath
(`classpathDependencyExcludes` on the `default-test` execution), so venue and
dev-mode plugin tests see the no-Kafka classpath of a venue process (ADR-037
rule I-1). The Kafka feed tests are in `ForkGroup5KafkaSuite`, run by a second
surefire execution (`kafka-feed-system-tests`, one fork) with Kafka present.
A single-class run of a Kafka feed test must select that execution:
`mvn -pl market-system-tests test-compile surefire:test@kafka-feed-system-tests -Dskip.system.tests=false -Dtest=...`.

### System tests run on a fixed venue clock (T-0218)

A system-test run does not depend on the time of day. Every venue the tests start runs on a custom clock that reads **Monday 2026-01-05 12:00 UTC** when the test JVM starts and advances at real speed, hours from every default trading-schedule boundary. (Before T-0218 a run that crossed 15:55 UTC had the scheduler open the closing auction under the tests, #213.)

- It is set up by `VenueTestClockListener` → `VenueTestClock.install()`, which sets the `market.clock.start` and `market.clock.anchor` system properties for the JVM. Nothing is needed in a test class or a profile.
- **To move time in a test**, autowire the venue's `ConfigurableApplicationContext` and use `VenueTestClock.setTime(...)` or `VenueTestClock.advance(...)`; always `VenueTestClock.reset(venue)` in `@AfterEach`. Move the clock to just before a schedule boundary and let the scheduler fire it. `VenueClockSystemTest` is the worked example.
- **A test that starts a venue process itself** adds `VenueTestClock.jvmArgs()` to the command line. That also passes the fork's temporary folder (below).

### System tests keep their files in `target/` (T-0262)

Each system-test fork runs with `java.io.tmpdir` set to `market-system-tests/target/system-test-tmp/fork-<n>`, created by `ForkTempDirListener`. Everything the tests and the venues they start put in the temporary folder lands there: Artio and Aeron working files, `Files.createTempDirectory` data, Tomcat work directories, and the files of venue processes the tests start and kill, which get the folder through `VenueTestClock.jvmArgs()`. After both surefire executions, `maven-clean-plugin` (execution `remove-system-test-tmp`) deletes the directory, so a green run leaves nothing behind in the machine's temporary folder or in `target/`. A run that fails, or one killed from outside, stops before that step and leaves the directory in `target/`; `mvn clean` removes it. Before T-0262 these files went to the machine's temporary folder and were never removed (about 40 GB on a development machine by 2026-10-13).

The Artio test clients (`ArtioFixTestClient`, `ArtioMarketDataTestClient`) give their libraries a monitoring file through `TestWorkFiles` (package `com.soliscode.market.test.work`, T-0424), removed when the client stops or the JVM exits. Artio's default, `fix-library-<id>`, is never removed (4 MB each).
- `-Dmarket.test.clock=system` runs the tests on the system clock.

Details, the properties and the rules for venue code: [venue-clock.md](venue-clock.md).

### System tests of the SBE market-data feed (T-0232)

The SBE feed (F-037, `market.md-sbe.*`) is off in every shared test profile. `SbeFeedSystemTest` starts its own Topology A venue with the feed on and is the pattern for a new SBE feed test:

- **Venue.** Start `MarketApplication` with profile `topology-a` plus `--market.md-sbe.enabled=true`, `--market.md-sbe.control-plane.fix.port=<free port>` and, so that no multicast is needed, `--market.md-sbe.default-plugin.channels.live-a=aeron:ipc` with a `live-a-stream-id` of the test's choosing. The feed publishes through the venue's embedded media driver.
- **Client.** `SbeFeedTestClient` (`market-test-support`) takes the control-plane port, a CompID the venue's membership knows and the venue's Aeron directory. `request('1', symbols...)` sends one control-plane `35=V`; `awaitReplies(mdReqId, n, timeout)` returns its `35=Y` replies as tag maps. The client is not told the data channel: `listen(acceptReply)` joins the live channel the reply names in tag `10001`, as a real subscriber must. `awaitTrade(predicate, timeout)` and `awaitSnapshot(instrumentId, timeout)` then wait for SBE messages on it.
- A trade's SBE `tradeId` is the fill id the order-entry execution report carries as `TradeReportID (571)`, which is how a test ties a print to the trade that caused it.

Until T-0232 the feed could not start in a venue process at all outside the Topology C relay: its publications needed an Aeron client only the relay profile declared, and the control plane and the plugin registry depended on each other in a cycle.

### The machine must stay awake during a system-test run (T-0224)

A system-test run is invalid if the machine is suspended while it runs (idle sleep, closing a
laptop lid, pausing a VM). Each venue context talks to an Aeron media driver and declares it
dead when the driver's keepalive is older than the client's driver timeout, 10 s by default. A
suspension is a pause of that length for every process at once, so on wake:

1. every Aeron client in every fork logs `DriverTimeoutException: … keepalive: age=<n>ms >
   timeout=10000ms`, terminates, and unmaps its counters file;
2. Artio's framer thread, still running, reads one of those counters and the JVM dies with
   `SIGSEGV` (`SEGV_MAPERR`) in `FixSenderEndPoints.poll` or `Framer.doWork`;
3. surefire reports `The forked VM terminated without properly saying goodbye`, several forks
   crash within milliseconds of each other, and the tests that had not run yet never run.

This is what the `hs_err_pid*.log` files that used to accumulate in `market-system-tests/`
recorded: of the 16 found on 2026-10-08, 15 faulted in Artio or Aeron code at an address on a
128-byte boundary, the size of one Aeron counter slot (the other was a Chronicle Queue tailer,
a different fault).

Three safeguards are built into the harness (`MachineSuspendGuard`, a JUnit Platform
`LauncherSessionListener` that runs once in each fork):

- On macOS each fork starts `caffeinate -i -w <its pid>`, which prevents **idle** sleep for as
  long as the fork lives. It cannot prevent a forced sleep: closing the lid on battery power
  still suspends the machine.
- On every platform a watchdog compares the wall clock with the monotonic clock. A suspension
  of 5 s or more is logged at ERROR as `MACHINE SUSPENDED for about <n> ms …`. If that line is
  in the log, discard the run and run it again: failures after it come from the suspension.
  The parent's surefire configuration turns off the console output of tests, so the line
  doesn't reach the suite log; the next safeguard leaves a record that does.
- A suspension of 10 s or more stops the fork (T-0381). The harness's Artio test clients
  keep Aeron's default 10 s driver timeout, so after a suspension that long the fork's
  shared test clients have declared their driver dead. The venues allow 60 s (their Aeron
  clients' driver timeout and their embedded driver's client-liveness timeout), so a longer
  suspension takes the venues down too. The guard writes
  `market-system-tests/target/machine-suspensions/suspension-<pid>-<time>.txt`, logs
  `MACHINE SUSPENDED, STOPPING THE FORK` and halts the fork with status 88.
  `scripts/release/system-suite.sh` clears that folder before the run. If the folder has
  files after the run, the script prints `INVALID RUN`, shows them, records nothing and exits
  3. `-Dmarket.test.suspend-halt-seconds=<n>` changes the limit, and `0` turns the halt off.
  On 2026-11-10 a 347 s lid-close sleep on battery crashed one fork in Artio's framer. It
  left another fork's shared Topology-A venue refusing logons, and that fork spent its last
  15 minutes on 20 s logon timeouts until surefire killed it.

A shared Topology-A venue that stops taking logons for any other reason is replaced
(T-0381). If `TopologyASystemTest` can't rebuild its shared clients against the venue, it
keeps the failure. The remaining tests of the class fail at once with that cause instead of
each waiting 20 s for a logon. After the class, `SharedVenueRecoveryListener` marks the
context dirty, so the next class boots a new venue.

On Linux, or for runs outside the system-test module (perf tests, a locally running venue),
keep the machine awake yourself (`systemd-inhibit`, `caffeinate -i <command>`).

### A fork that stops making progress is stopped (T-0295)

On 2026-10-27 a suite run sat idle for 80 minutes. A Topology C test venue's order-entry engine had wedged (below), and closing it before the next class waited for good. Nothing bounded either wait. Two limits now do:

- **`ForkStallWatchdog`**, a JUnit Platform `LauncherSessionListener` like `MachineSuspendGuard`, notes every test started or finished in its fork. After 10 minutes with neither (`-Dmarket.test.stall-limit-seconds=<n>` changes the limit; the longest test takes about 2.5 minutes), it:
  1. writes every thread's full stack, with the locks each holds and waits on, to `market-system-tests/target/fork-stalls/fork-stall-<pid>-<time>.txt`;
  2. logs `FORK STALLED: … Thread dump in <file>` at ERROR;
  3. halts the fork. Surefire reports it as a crashed fork, and the run fails within minutes.
- **`forkedProcessTimeoutInSeconds` = 2400** in the surefire configuration kills a fork that has not finished in 40 minutes (the longest fork group takes about 16). It is the backstop for a fork the watchdog cannot stop.

A run that ends this way is a failed run. The dump in `target/fork-stalls` is its forensics.

**The wedge itself, and why it no longer happens.** The Topology C bundles in a fork share one media driver (T-0053), and every order-entry engine uses library streams 13 and 14.
1. When a bundle closed, its engine's inbound publication still held its last messages (the logouts it sent while closing), unread. Aeron keeps a closed publication until it is read to the end or lingers out.
2. The next bundle's engine, started a second later, joined that publication and indexed those messages.
3. Artio looks up each indexed message's archive recording and waits for it with no limit. This publication was never recorded by the new engine, so the indexer waited for good. The framer then blocked behind it: no session logged on, no library connected, and the engine could not be closed.

Two changes in `market-app` address it (see [market-app.md](../modules/market-app.md#artio-engines-on-a-shared-media-driver-t-0295)):
- an engine that logs messages (the order-entry engine) does not start while its library streams still carry publications on its media driver;
- an engine thread that waits more than 2 s is logged as `ARTIO ENGINE WAITING`, with the driver's counters.

### Running a venue from outside the project (T-0257)

[standalone-venue.md](standalone-venue.md): the command, the JVM flags, the minimum configuration, the readiness file (`market.readiness-file`) and stopping with SIGTERM.

### Releases (T-0263)

Every build installs `0.1-SNAPSHOT` unless told otherwise: the poms take their version from the `revision` property (Maven's CI-friendly versions), default `0.1-SNAPSHOT`, and the flatten plugin writes the resolved version into the installed poms. Task branches therefore never touch a released version.

A **release** is a build of `master` installed as `0.1.N` and tagged `v0.1.N`. Since T-0284 a release is made only on request, through the `/release` command (`.claude/skills/release/`), not after every merge. It covers every task merged since the previous tag. The release commit and its tag are pushed to origin (`--push`, since 0.1.30); the artifacts stay local, installed in `~/.m2` and never deployed to a remote repository. (T-0268: versions starting `1.` are kept for public releases. The first thirteen releases were made as `1.0.N` and renumbered `0.1.N` on 2026-10-20, with N unchanged and each rebuilt from its original commit.) The steps `/release` follows:

```bash
mvn -o -DskipTests -DskipITs -Djacoco.check.skip=true -Dskip.system.tests=true install   # gated install (on each task branch)
scripts/release/system-suite.sh                                                # one full suite; records a green result for the tree
# ... squash-merge each task to master ...
# then, on /release (on master; the suite runs again only if this tree has no record):
scripts/release/release.sh --caller-visible /path/to/notes.md --push
scripts/publish-javadoc.sh 0.1.N                                               # the release's Javadoc to the Pages site (T-0468)
```

- `scripts/release/system-suite.sh` runs the full system suite once and, if it ends `Failures: 0, Errors: 0` on a tree with no local changes (outside `.idea/` and `.claude/`), records that in `.git/release-evidence/<tree hash>`. A squash merge whose tree is identical to the task branch's carries the branch's record.
- `scripts/release/release.sh` refuses to run off `master`, with local changes, or without that record. It takes the next `N` after the highest `v0.1.*` tag, runs `PluginApiSignaturesTest` (T-0585: the plugin API's number against the previous release, before the new tag exists; ADR 051 §2), runs the gated install with `-Drevision=0.1.N`, appends the release to `RELEASES.md` (commit, suite result, the caller-visible changes from the given file, the settings added, removed, renamed or changed since the previous release (T-0277, `scripts/release/settings-diff.py`), and the tasks merged since the previous tag), commits that as `Release 0.1.N`, tags the commit `v0.1.N` (the tag's message is the same notes), and with `--push` pushes both.

**Using a release from another project.** Depend on `com.soliscode:<module>:0.1.N`; the venue's executable jar is `com.soliscode:market-app:0.1.N:jar:boot` (in the local repository: `~/.m2/repository/com/soliscode/market-app/0.1.N/market-app-0.1.N-boot.jar`). Read `RELEASES.md`'s "Caller-visible changes" before moving to a later version. A release is installed in this machine's local Maven repository only; nothing is published to a remote registry.

Tests that start a boot jar find it in the module's `target/` by pattern (`BootJars`), so they work with either version.

**The settings catalog (T-0277).** Every build of `market-app` writes `META-INF/market-settings.json`: every `market.*` setting the venue reads, with its type and allowed values, its default (what the venue uses when a settings file leaves it out, or none), a description, where it applies, and whether it can be changed at runtime. It is in the venue's jar and installed as its own artifact, `com.soliscode:market-app:0.1.N:json:settings` (`~/.m2/repository/com/soliscode/market-app/0.1.N/market-app-0.1.N-settings.json`); its page is [settings.md](settings.md). It is generated in `market-app`'s `process-classes` phase by `SettingsCatalogGenerator`, from:
- Spring's configuration processor output: the `@ConfigurationProperties` records' settings, described from their `@param` Javadoc;
- `market-app/src/main/resources/META-INF/additional-spring-configuration-metadata.json`: the keys read directly in code (`@Value`, `Environment.getProperty`, `@ConditionalOnProperty`);
- the records bound against `application.yml` alone, for the defaults;
- `META-INF/market-settings-scope.yml`: where each group of settings applies;
- `META-INF/market-settings-fields.yml`: the keys each item of a list setting may set (T-0354). Spring's metadata names only the list (`market.instruments`), so the catalog gives that setting a `fields` array, one entry per key the item's record binds (`trading-mode`, `price-band.enabled`, …), each with its `key`, `type` (and `allowedValues`), `default`, `required`, `description` and, when retired, `deprecated`. The types come from the record; the file gives the rest. The generator fails the build when the file and the record do not name the same keys;
- the runtime-changeable keys (Feature 031's `ConfigKey`s).

`SettingsCatalogTest` fails the build for a key the code reads that the catalog lacks, a setting without a description or a scope, a key an instrument binds that `market.instruments`' fields do not name, or a `settings.md` that is not the generated page (copy `market-app/target/market-settings.md` over it). A new setting therefore needs its record's `@param`, or an entry in the additional metadata, and a scope; a new key on an instrument needs an entry in `market-settings-fields.yml`.

**Public releases (T-0272).** `release.sh --public` makes a release that a soak run vouches for. It refuses unless a full-length soak run (below) passed on a release whose commit is `HEAD` or at most `--soak-max-commits` (default 10) commits before it. The release is numbered `0.1.N` like any other; its `RELEASES.md` entry says it is public and names the soak run and its results. Every release commit also carries the soak log as it stands (`soak-log.sh`).

### The published Javadoc (T-0468)

Each release's Javadoc is published to the project's GitLab Pages site, `https://soliscode.gitlab.io/soliscode-market/0.1.N/`, with the newest at `/latest/` (a redirect to `/0.1.N/`) and an index of the versions deployed at the root: the newest three (`soliscode.javadoc.site.versions`, the parent's default; market sets none). The site is members only (Pages access `private`, as the project is), so a reader signs in to GitLab. It is soliscode-parent's design (its `docs/design/reference/documentation.md` §3), with the parent's script and pipeline file used unchanged:

- **`scripts/publish-javadoc.sh 0.1.N`**, run by `/release` once the release is pushed (`.claude/skills/release/`, step 5). It refuses unless the tag exists, no `-D` is set in `MAVEN_OPTS` and the other JVM option variables, `MAVEN_ARGS` is unset, and no other Maven build is running. It refuses a Pages site or package registry that reaches wider than the repository. It builds the tag's site in a temporary worktree with `mvn -B -Drevision=0.1.N -DskipTests -Dmaven.test.skip.exec=true package site`: no unit test, no system suite (`-Dmaven.test.skip.exec` reaches `market-system-tests`, whose POM sets `skipTests` from `skip.system.tests`), and no test run again by the test phase the site's Surefire report forks (soliscode-parent T-0035, the user's decision of 2026-11-23); the release ran them all. The root's aggregate report resolves the modules' jars, test jars included, at `0.1.N` from `~/.m2`, where the release installed them, so the script publishes only a version this machine released or has installed. It stores `target/site/en/apidocs/` as the generic package `javadoc/0.1.N/javadoc.zip` (a stored version is never rebuilt: to replace one, delete the package version in GitLab first), starts the pipeline on the project's default branch, `master`, from which GitLab reads `.gitlab-ci.yml` (soliscode-parent T-0036), runs the project runner for its one job, and then checks the deployed site over HTTP: for a members-only site, that each page redirects a stranger to sign in. `--check 0.1.N` reads the project's settings and the runner's readiness and changes nothing.
- **What the site leaves out** (the user's decision of 2026-11-24; soliscode-parent T-0037, its `documentation.md` §3.7): the root POM sets `soliscode.javadoc.site.excludePackageNames` to `com.soliscode.market.*.artiogen:com.soliscode.market.*.artiogen.*`, Artio's generated FIX 4.4 codecs in `market-session` and `market-admin` (a package and its subpackages are two entries), and `soliscode.javadoc.site.skippedModules` to `market-test-support,market-perf-tests`, the test-support module (with its own copy of the codecs, `com.soliscode.market.test.fix.standard`) and the benchmarks. With all three copies of the codecs in, the aggregate was 730 MB, and a Pages deployment, which holds every stored version, is capped at 1 GB. The properties reach the site reports alone: the Javadoc gate at `verify` still checks every package of every module.
- **`.gitlab-ci.yml`** and **`scripts/pages-site.sh`**, the pipeline the script starts (§4) and its one job's work (v0.1.19, T-0475): it downloads the versions the script names, the newest three stored, points `latest/` at the newest, and deploys them as one site, since a deployment replaces the site; it refuses a site over 10^9 bytes or 200,000 entries before GitLab does (a warning above 80%).
- **One-time setup**, done once per project and per publishing machine, each with the user's approval: Pages access members only (`pages_access_level` `private`, the project's setting); Pages' unique domain off, so the URL is the one above; `brew install gitlab-runner`, Docker running, then `scripts/publish-javadoc.sh --register-runner`, which creates a project runner in GitLab, tagged `soliscode-pages` and locked to the project, and registers it in `~/.gitlab-runner/config.toml` as `soliscode-market-82409862-pages-<LocalHostName>` without printing its token. Nothing runs in the background: the script starts the runner for each publish.
- **A failed publish** does not undo the release: the tag and the artifacts stand. Running the script again skips a stored version.
- **The site's size** (Codex's review of T-0468; retention and the size check from soliscode-parent#41, taken with parent 0.1.19 in T-0475): GitLab.com caps a Pages deployment at 1 GB. Each deployment holds the newest three stored versions, about 86 MB each (2026-11-24, with the exclusions above), and `latest/` is a redirect, not a copy. Older versions stay in the package registry but leave the site, so a link to an older `/0.1.N/` stops working. `scripts/pages-site.sh` measures the site in the job and refuses one over the caps, saying what to change.
- **Limits** (the parent's, stated rather than prevented): publish from one machine at a time, since two publishes at once could deploy the older version list last; and give no one the Guest role, since GitLab lets a Guest read a members-only Pages site though not the private repository.

### Soak tests (T-0272)

Four kinds of test, by what they answer and when they run:

| Kind | Answers | Length | Runs | Gates |
|---|---|---|---|---|
| Unit (each module) | does this class work? | seconds | every edit | every commit |
| System (`market-system-tests`) | does the venue behave, end to end? | about 10 minutes | every merge | every release (`system-suite.sh`) |
| Perf (`market-perf-tests`) | how fast, against the targets? | minutes | on demand | nothing |
| Soak (`market-soak-tests`) | does it hold up over time (heap, disk, handles, drift)? | hours | weekly, and before a public release | public releases (`release.sh --public`) |

**The module.** `market-soak-tests` holds the soak tests (`*SoakIT`) and nothing else holds one: `SoakMembershipTest`, which runs in every build, fails on a `*Soak*` source or a `soak` package anywhere else, and on an integration test in the module not named `*SoakIT` (the name that marks a soak test; since parent 0.1.19 Failsafe selects every `*IT`, T-0475). The module depends on no other module of the build. A soak test runs a **released** venue, as a caller does: the boot jar of `market.soak.version` from the local Maven repository (`-Dmarket.soak.jar=<path>` runs an unreleased jar instead, which counts for no release). Every build skips the soak tests (`skip.soak.tests`, default `true`).

**A test** has a short length (about 20 minutes, to check a change) and a full one (what a release is judged on); `-Dmarket.soak.length=short|full`, and `-Dmarket.soak.minutes` overrides both. Its pass rule is in its code, agreed when it is written. Its evidence goes to `market-soak-tests/target/soak/<time>-<test>/`: `run.properties` (release, jar, length, JVM, machine), `load.csv` (the machine's load average each minute), what the test writes, and `result.properties` (verdict, reason, measurements).

| Test | Short | Full | Passes when |
|---|---|---|---|
| `HeapSoakIT` (T-0271) | 20 min | 6.5 h | at about 1,000 orders a second on 100 instruments, the venue's live heap grows by less than 0.5 MB a minute over the run's second half, with no rejects |

**Running them.**

```bash
scripts/release/soak-suite.sh                        # the latest release, full length, once the machine is quiet
scripts/release/soak-suite.sh --version 0.1.18 --length short
mvn -o verify -pl market-soak-tests -Dskip.soak.tests=false -Dmarket.soak.version=0.1.18 -Dit.test=HeapSoakIT
```

`soak-suite.sh` waits until the one-minute load average stays below `SOAK_QUIET_LOAD` (default half the CPUs) for three minutes (`--no-wait` skips this; `--wait-limit <minutes>` gives up), then runs every soak test under `caffeinate -i`. It records each run, passed or failed, in `<git common dir>/soak-evidence/<release>/<time>.properties`, which every worktree of the repository shares. `scripts/release/soak-log.sh` writes the records to [soak-results.md](soak-results.md), one row per test per run, newest first, so drift between releases shows; `release.sh` runs it for every release commit.

**The weekly run.** `scripts/release/soak-weekly.sh` soaks the latest release at full length from a worktree of its own (`SOAK_WORKTREE`, default `../market-soak`, on `master`), so it never touches a development checkout, and skips the week if the machine is not quiet within six hours. To schedule it every Sunday at 01:00 with launchd:

```bash
sed "s|REPO|$PWD|g" scripts/release/com.soliscode.market.soak-weekly.plist \
    > ~/Library/LaunchAgents/com.soliscode.market.soak-weekly.plist
launchctl load ~/Library/LaunchAgents/com.soliscode.market.soak-weekly.plist
# remove: launchctl unload ~/Library/LaunchAgents/com.soliscode.market.soak-weekly.plist && rm ~/Library/LaunchAgents/com.soliscode.market.soak-weekly.plist
```

Its output goes to `../market-soak.log`. On a machine with a GitLab runner, a scheduled pipeline running `scripts/release/soak-weekly.sh` does the same.

**Policy.** Soak tests are never run as a routine check and never re-run to confirm a result: a run is unattended, against a release, with its pass rule fixed in advance. A failure is filed with its evidence directory.

## 2. Module Graph

> Regenerated from the root `pom.xml` `<modules>` list and each module's real
> `pom.xml` dependencies (T-0146). If you add, remove, or re-wire a module,
> update this section in the same change.

```mermaid
graph TD
    market_api["market-api"] --> market_plugin_api["market-plugin-api"]
    market_refdata["market-refdata"] --> market_api
    market_transport["market-transport"] --> market_api
    market_session["market-session"] --> market_api
    market_sequencer["market-sequencer"] --> market_api
    market_sequencer --> market_transport
    market_matching["market-matching"] --> market_api
    market_rfq["market-rfq"] --> market_api
    market_marketdata["market-marketdata"] --> market_api
    market_audit["market-audit"] --> market_api
    market_admin["market-admin"] --> market_api
    market_admin --> market_transport
    market_eod["market-eod"] --> market_api
    market_event_feed_core["market-event-feed-core"] --> market_api
    market_event_feed_core --> market_transport
    market_event_feed["market-event-feed"] --> market_event_feed_core
    market_aggregation["market-aggregation"] --> market_api
    market_aggregation --> market_cluster["market-cluster"]
    market_aggregation --> market_transport
    market_cluster --> market_api
    market_cluster --> market_matching
    market_cluster --> market_transport
    market_cluster --> market_rfq
    market_app --> market_aggregation
    market_app["market-app"] --> market_refdata
    market_app --> market_session
    market_app --> market_sequencer
    market_app --> market_matching
    market_app --> market_rfq
    market_app --> market_marketdata
    market_app --> market_audit
    market_app --> market_transport
    market_app --> market_eod
    market_app --> market_admin
    market_orchestrator["market-orchestrator"] --> market_api
    market_orchestrator --> market_admin
    market_test_support["market-test-support"] --> market_api
    market_test_support --> market_app
    market_test_support --> market_matching
    market_system_tests["market-system-tests\n(test only)"] -.-> market_app
    market_system_tests -.-> market_admin
    market_system_tests -.-> market_test_support
    market_system_tests -.-> market_event_feed
    market_system_tests -.-> market_orchestrator
    market_container_tests["market-container-tests\n(test only)"] -.-> market_app
    market_container_tests -.-> market_test_support
    market_perf_tests["market-perf-tests"] --> market_marketdata
    market_perf_tests --> market_matching
    market_perf_tests --> market_transport
    market_perf_tests --> market_test_support
    market_soak_tests["market-soak-tests (no module dependencies)"]
    market_coverage["market-coverage\n(aggregator)"] -.-> market_system_tests
```

> Dashed arrows are test-scope (or, for `market-container-tests` → `market-app`,
> provided-scope) dependencies. Several business-logic modules additionally carry a
> **test-scope** dependency on `market-refdata` for in-memory fixtures
> (`market-session`, `market-rfq`, `market-marketdata`, `market-admin`); test-scope
> edges inside business modules are omitted from the diagram for readability and
> never affect the production classpath.

| Module | Depends On (compile) | Description |
|--------|----------------------|-------------|
| `market-plugin-api` | (none) | The plugin interfaces (FIX order-entry dialects, FIX market-data formats) and the ten core types they use, versioned on their own (1.1.0; ADR 051, T-0413): what a plugin built outside the venue compiles against. The dependency root |
| `market-api` | market-plugin-api | Shared domain types and interfaces; re-exports the plugin API's types under their old packages (T-0413) |
| `market-refdata` | market-api | In-memory reference-data implementations of the api service interfaces (membership, instruments, instrument groups, system config, effective-config resolution). Wired by `market-app`; business modules use it at test scope only (T-0144) |
| `market-transport` | market-api | Transport and codec implementations |
| `market-session` | market-api | FIX session layer |
| `market-sequencer` | market-api, market-transport | Sequencer layer (sole business-logic exception to layer isolation — wraps Chronicle Queue directly) |
| `market-matching` | market-api | Matching layer |
| `market-rfq` | market-api | RFQ engine |
| `market-aggregation` | market-api, market-cluster, market-transport | A replica of the aggregation cluster (ADR 054, ADR 055; T-0539): reads every matching shard's output and log recordings through `market-cluster`'s readers, keeps each client order's record, and writes checkpoints. No Spring and no `io.aeron.cluster` import; `market-app` runs it as the role `aggregation-replica`. Its cluster tests use `market-cluster`'s test-jar (`SpikeCluster`) |
| `market-marketdata` | market-api | Market data broadcast |
| `market-audit` | market-api (and `jackson-databind`, T-0309) | Off-critical-path audit services |
| `market-admin` | market-api, market-transport | Admin interface: FIX admin sessions, REST controllers, JMX MBeans (Spring web/JMX annotations sanctioned here — see "Spring annotation confinement" below). DI wiring still lives in `market-app` |
| `market-eod` | market-api | End-of-day processing: settlement position computation, file generation, daily volume reset (Feature 029) |
| `market-event-feed-core` | market-api, market-transport | Transport-agnostic core of the market event feed (ADR-037, T-0188): read-only Chronicle tailers over the command log, event log, book-changed log and admin broadcast; checkpointing; projections; `FeedSink` output interface. Not a venue process: embedded by the Kafka output (`market-event-feed`, T-0197) and the WebUI venue plugin (`admin-ui`, T-0198). Test scope only on `market-matching` / `market-sequencer` (writer-layout contract tests) |
| `market-event-feed` | market-event-feed-core | The market event feed's Kafka output (ADR-037, T-0197): a standalone Spring Boot process (orchestrator role `event-feed`, own boot jar) mapping `FeedSink` onto compacted state topics and retained event topics. The only module allowed `org.apache.kafka` (`kafka.ban.skip=true`); publishes a test-jar with the embedded KRaft test broker |
| `market-app` | market-refdata, market-session, market-sequencer, market-matching, market-rfq, market-marketdata, market-audit, market-transport, market-eod, market-admin | Spring Boot entry point, DI wiring |
| `market-orchestrator` | market-api, market-admin | Production orchestration: coordinator + agent + venue state machine (ADR 026). A standalone Spring Boot application |
| `market-test-support` | market-api, market-app, market-matching | Shared test infrastructure: `ArtioFixTestClient`, `FixpTestClient` (Feature 042's standard FIXP/SBE client, its SBE codecs generated from its own schema copies in `src/main/sbe`), market-data test clients, FIX message builders, topology test base classes. Compile-scope deps because it is a published test-infra library; never on a production deployment classpath |
| `market-system-tests` | market-app, market-admin, market-test-support, market-event-feed (+ test-jar), market-orchestrator (all test scope) | **Test only.** End-to-end system tests via the external FIX wire API. Excluded from `mvn test` by default; run via `mvn -pl market-system-tests test -Dskip.system.tests=false` (install the reactor first). See [system-tests.md](../system-tests.md) and [system-test-execution-model.md](system-test-execution-model.md) |
| `market-container-tests` | market-app (provided), market-test-support (test) | **Test only.** Container/orchestration-level tests |
| `market-perf-tests` | market-marketdata, market-matching, market-transport, market-test-support | JMH benchmarks + latency/throughput/allocation ITs. Gated behind `-Dskip.perf.tests=false` |
| `market-soak-tests` | none (runs a released venue jar) | Soak tests (`*SoakIT`): long runs against a release. Gated behind `-Dskip.soak.tests=false`; run by `scripts/release/soak-suite.sh` (T-0272) |
| `market-coverage` | market-system-tests | Jacoco aggregation module |

`market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, and `market-eod` depend only on `market-api` at compile scope (and, through it, `market-plugin-api`, T-0413). They never reference a `Transport`, `Codec`, or reference-data implementation — those are injected by `market-app` at startup. This is the compile-time enforcement of the layer-decoupling rule.

`market-sequencer` is the sole business-logic exception: it depends on both `market-api` and `market-transport` because it wraps Chronicle Queue directly via `SequencerLogTransport` (see [ADR 010](../../system-design/system/decisions/010-sequencer.md)).

`market-admin` depends on `market-api` and `market-transport` (for `AdminTransport` and SBE-encoded admin messages). It does not depend on any business-logic module — consistent with the layer isolation laws. In Topology A, `market-admin` components are embedded in `market-app`.

### Spring annotation confinement

Spring annotations are confined to the **application/composition modules**:

- **`market-app`** — all DI wiring: `@Configuration`, `@Bean`, `@Component`, `@Scheduled`, `@ConditionalOnProperty`, `@Profile`, and the per-subsystem `@ConfigurationProperties` records.
- **`market-admin`** — the operator-facing surface only: `@RestController` / `@*Mapping` / `ResponseEntity` for the admin REST API and `@ManagedResource` / `@ManagedOperation` for the JMX MBeans. No `@Configuration` or `@Component` — `market-app`'s `AdminConfiguration` wires the beans.
- **`market-orchestrator`** — a standalone Spring Boot application (ADR 026), deployed separately from the venue JVMs.

The business-logic modules (`market-session`, `market-sequencer`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-eod`, `market-transport`, `market-refdata`, `market-api`) contain **zero** Spring imports — verified per module; keep it that way.

### Persistence Modules (Optional)

Command log I/O (`SequencerLogWriter`, `SequencerLogReplayer`) lives in `market-sequencer` — the sequencer is the sole writer of the command log (see [ADR 010](../../system-design/system/decisions/010-sequencer.md)). Matching-layer persistence (`EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`) lives in `market-matching`. Chronicle Queue is an **optional dependency** of both `market-sequencer` and `market-matching` (present at runtime only in Topology B/C). The `market-app` module conditionally activates persistence components via `@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")`; persistence beans are not instantiated in Topology A.

The `OrderContextStore` persistence log in `market-session` follows the same Chronicle Queue pattern. On restart, the store is **fully** rebuilt by replaying the log from the beginning (hard requirement, P-08 — partial recovery is not acceptable). After the store rebuild, the session layer reads the matching-layer event log from its last watermark position to catch up on fills that arrived during the outage, then gates Logon requests until both replay steps are complete.

### Planned modules — designed but not yet built

The following modules appear in the observability design (ADR 006 / Feature 010-observability, and the market-data sink design in Feature 006)
but **do not exist in the repository**; they are listed here so the design intent
is not lost and so nobody goes looking for them in the build (T-0146 removed them
from the module graph above, where they were previously listed as if real):

| Planned module | Purpose | Status |
|----------------|---------|--------|
| `market-sink-questdb` | QuestDB time-series sink (`TimeSeriesSink` impl) | never created |
| `market-sink-timescaledb` | TimescaleDB time-series sink | never created |
| `market-sink-influxdb` | InfluxDB time-series sink | never created |
| `market-metrics-prometheus` | Prometheus pull metrics registry | never created — Prometheus export currently rides Spring Boot Actuator in `market-app` |
| `market-metrics-statsd` | StatsD push metrics registry | never created |

When (if) these are built, each follows the auto-configuration pattern: an
independent Maven module added as an `<optional>` dependency of `market-app`,
activated by classpath presence plus its `market.market-data.sink.type` /
metrics-export configuration. The `MarketDataPoint` sink queue hand-off in the
MD event pump and `MetricsConfiguration`'s Agrona `CountersManager` bridge are
the integration points.

## Queue Sizing Rationale

The following formula guides capacity selection for each major queue. All capacities must be powers of 2 (required by JCTools).

| Queue | Formula | Example | Config Key |
|-------|---------|---------|-----------|
| `MpscArrayQueue` (inbound command queue per session thread, session → sequencer) | `peak orders/s × expected sequencer latency headroom` | 10 000 orders/s × 0.01 s = 100; round up to nearest power of 2 = **128** | `market.transport.inbound-queue-capacity` |
| `SpscArrayQueue` (outbound event queue per session, matching → session) | `peak fills/s × max session processing time` | 10 000 fills/s × 0.005 s = 50; round up = **64** | `market.transport.outbound-queue-capacity` |
| `BookChanged` pool (market data, matching → market-data thread) | `max depth levels × instruments × snapshot burst factor` | Operator-sized based on deployment; no single formula applies universally | `market.market-data.pool-size` |

**Notes:**
- The inbound queue formula assumes the sequencer processes commands within 10 ms under peak load; size up if sequencer latency budget is larger.
- The outbound queue formula assumes the session layer processes each event within 5 ms; size up for high-fanout sessions (e.g. sessions receiving fills for many instruments simultaneously).
- The `BookChanged` pool must absorb bursts where all monitored instruments update simultaneously (e.g. index rebalance). A burst factor of 4–8× the depth × instrument count is a reasonable starting point.
- All queue capacities are validated at startup by `MarketConfigValidator`; an undersized queue relative to `market.pre-trade.max-resting-orders` triggers a startup error.

## 3. Code Generation

| Generator | Input | Output | When |
|-----------|-------|--------|------|
| SBE compiler (`sbe-tool` Maven plugin) | XML schema in `market-transport/src/main/resources/` | Flyweight encoder/decoder classes in `market-transport/target/generated-sources/` | `generate-sources` Maven phase |

SBE codecs are generated from an XML schema by a Maven plugin configured in `market-transport/pom.xml`:

```xml
<plugin>
  <groupId>uk.co.real_logic</groupId>
  <artifactId>sbe-tool</artifactId>
  <executions>
    <execution>
      <phase>generate-sources</phase>
      ...
    </execution>
  </executions>
</plugin>
```

## 4. CI Pipeline

Every gate runs on the developer's machine (§1, and `scripts/release/` for the suite and releases). GitLab runs one pipeline, `.gitlab-ci.yml` at the root (T-0468): its one job, `pages`, puts the Javadoc that `scripts/publish-javadoc.sh` built and stored together into the Pages site ("The published Javadoc", §1). It builds nothing and runs no gate. Only a pipeline created through the API runs (`workflow:rules`: `CI_PIPELINE_SOURCE == "api"`), so no push, merge request or schedule starts one, and the job is tagged `soliscode-pages`, so only the project runner on the publisher's Mac takes it, never GitLab's instance runners. Both files are soliscode-parent's, installed unchanged by `soliscode:docs` from the tag of market's parent version (`docs/.doc-templates-version`) and replaced, not edited, when market moves `<parent>`. `glab ci lint .gitlab-ci.yml` checks the file before it is committed.

## 5. Local Development

### Local Dev Setup

Run once per clone:

```bash
./scripts/install-git-hooks.sh
```

This symlinks every script under `scripts/git-hooks/` into `.git/hooks/` (backing up any existing hook to `<name>.local`) so updates to the committed hook source flow through automatically. Re-running is safe.

**Hooks installed:**

| Hook | What it does | Bypass (use sparingly) |
|---|---|---|
| `pre-commit` | For each staged `.java` in a module, resolves the owning Maven module and runs `mvn -pl <modules> -am -DskipTests -Djacoco.check.skip=true validate compile test-compile`; a staged file under `config/checkstyle/rules-it` runs the rules test (`mvn -N integration-test`). Checkstyle, the enforcer, the licence gate and ErrorProne + NullAway run in Maven's normal validate / compile phases, fixed by the parent so that no flag turns them off. | `git commit --no-verify` (WIP branches only; never on `main`) |
| `pre-push` | Refuses force-pushes to `refs/heads/main` (any non-fast-forward push to main fails with a clear error). Other branches are unguarded — feature branches and WIP refs can force-push freely. | `git push --no-verify` (emergencies only) |

**ErrorProne severity.** Since T-0371 every ErrorProne warning fails the compile (the parent's `failOnWarning`), and NullAway runs at ERROR: there is no per-check list to ratchet any more. Market's earlier list (`ArrayRecordComponent`, `NonAtomicVolatileUpdate`, `UnusedVariable`, `RedundantControlFlow`, `BooleanLiteral`) is a subset of what now fails. One check market had turned on no longer runs: `UnnecessarilyFullyQualified` is off by default in ErrorProne 2.52.0, and the parent does not enable it, so a needlessly qualified name (`java.util.Objects.requireNonNull` with `Objects` importable) is no longer refused. How to act on a finding: [static-analysis.md](static-analysis.md).

**IntelliJ IDEA setup:**

1. Install the *Checkstyle-IDEA* plugin (Preferences → Plugins → Marketplace).
2. Configure it with both rulesets: Preferences → Tools → Checkstyle → add the parent's `soliscode/checkstyle.xml` (from `soliscode-build-tools-0.1.19.jar` in `~/.m2/repository/com/soliscode/soliscode-build-tools/0.1.19/`, or `~/dev/soliscode-parent/soliscode-build-tools/src/main/resources/soliscode/checkstyle.xml`) and market's `config/checkstyle/market-rules.xml` → make both active → enable "Scan Test Sources".
3. NullAway / ErrorProne run via the Maven import — no plugin setup needed; findings appear in the *Build* tool window when you run `mvn compile`.

### Test Framework

| Concern | Library |
|---------|---------|
| Test runner | JUnit 5 (Jupiter) |
| Assertions | AssertJ |
| Mocking | Mockito |
| Benchmarks | JMH |
| In-memory DB (tests) | H2 (test scope only) |

**H2:** Declared with `test` scope; never included in production builds. Production JDBC config requires PostgreSQL to be reachable at startup.

**JMH:** Benchmarks live in `market-matching`. Run after `mvn package` with the shaded benchmark JAR.

**etcd (Topology B/C/D/E tests and HA tests):** Tests that exercise real etcd CAS / lease / watch semantics use the [`EtcdTestHarness`](../../../market-test-support/src/main/java/com/soliscode/market/test/etcd/EtcdTestHarness.java) — a `ProcessBuilder`-launched local etcd binary on ephemeral 127.0.0.1 ports, with health-wait + SIGTERM teardown. It avoids the Docker daemon dependency that Testcontainers requires (T-0081's spike hit a 37-minute Docker hang).

Install the etcd binary once per dev host:

- **macOS:** `brew install etcd`
- **Debian / Ubuntu:** `apt install etcd-server etcd-client`
- **Other:** download the official release tarball from etcd-io/etcd on GitHub; place the `etcd` binary on `$PATH` or in `/usr/local/bin`.

Tests using the harness guard with `@EnabledIf("com.soliscode.market.test.etcd.EtcdTestHarness#isAvailable")` and skip cleanly when the binary isn't present. CI runners install etcd in the workflow setup step.

### Configuration for Development

The units of every price-valued setting, a worked example, and sizing for about 100 instruments: [instrument-configuration.md](instrument-configuration.md) (T-0258).

#### Topology A (single process, no DB, no persistence)

```yaml
# application.yml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  order-entry:
    port: 9876
  market-data:
    port: 9877
    depth: 1
  features:                                # Venue feature catalog (Feature 034)
    order-types:        [LIMIT, MARKET, STOP, STOP_LIMIT, ICEBERG, PEGGED]
    time-in-force:      [DAY, GTC, IOC, FOK, GTD]
    sides:              [BUY, SELL]
    peg-types:          [PRIMARY, MIDPOINT, MARKET, BID_ASK]
    market-data:        [SNAPSHOT, INCREMENTAL]
    pre-trade:          [SELF_MATCH_PREVENTION, PRICE_BAND, POSITION_LIMITS,
                         OPEN_EXPOSURE_LIMITS, RATE_LIMITING, DUPLICATE_CLORDID_CHECK]
    quote-management:   [RFQ]              # legacy market.rfq.enabled is the deprecation alias
    auxiliary-channels: [DROP_COPY, ADMIN_REST]
    session-layer:      [RESEND_REQUEST, CANCEL_ON_DISCONNECT, MULTI_SESSION_PER_FIRM, OE_DIALECT_NEGOTIATION]
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  firms:
    - name: "Default Firm"
      sessions:
        - target-comp-id: CLIENT1
          cancel-on-disconnect: true
          allowed-instruments: "*"
  sessions:
    acceptor-comp-id: MARKET
    list:
      - target-comp-id: MDCLIENT1
        session-type: MARKET_DATA
```

> **Test YAMLs** under `market-system-tests/`, `market-perf-tests/`, `market-container-tests/`, and topology test resources do not enumerate `market.features` directly. They import the platform-full baseline:
>
> ```yaml
> spring.config.import: classpath:application-features-full.yml
> ```
>
> `application-features-full.yml` (in `market-app/src/main/resources/`) enables every catalog value whose `FeatureStatus` is `Implemented`. Tests that need a restricted venue override the relevant `market.features.<category>` key — Spring's list-merging contract is replacement, so an override entirely supplants the baseline value for that category. See [Feature 034 design.md](../features/034-feature-catalog.md) and [assembly-and-config.md](../cross-cutting/assembly-and-config.md) for the full catalog schema and migration story.

#### JDBC Config (multi-process topologies)

```yaml
# bootstrap section (always YAML)
market:
  config:
    source: JDBC
    datasource:
      url: jdbc:postgresql://localhost:5432/market
      username: market_user
      password: secret
```

All `market.*` properties except `market.config.*` are then read from the `market_config_properties`, `market_instruments`, `market_sessions`, and `market_session_instruments` tables. Flyway migrations create the schema on startup.

#### Multi-Process Profile Override

```yaml
# application-multi-process.yml
market:
  topology: MULTI_PROCESS_LOCAL
  transport:
    type: SOCKET
    matching-host: localhost
    matching-port: 7001
    market-data-host: localhost
    market-data-port: 7002
  codec:
    type: TEXT
  persistence:
    enabled: true
```

Activate with `spring.profiles.active=multi-process`.

## 6. Recommended JVM Flags (Topology B/C Production)

NFR N-01 (≤1 ms round-trip) and N-03 (allocation-free hot path) require a low-pause GC collector. ZGC with generational mode is the required configuration for production deployments.

```bash
# Minimum required flags for Topology B/C
-XX:+UseZGC
-XX:+ZGenerational
-Xms8g -Xmx8g          # heap size: set min = max to prevent resizing pauses
-XX:+AlwaysPreTouch     # pre-fault all heap pages at startup to avoid page-fault latency on first access
-XX:+DisableExplicitGC  # prevent System.gc() calls from triggering pauses on the critical path

# GC logging (for pause analysis; rotated to avoid disk pressure)
-Xlog:gc*:file=logs/gc.log:time,uptime,level,tags:filecount=5,filesize=20m
```

**Why ZGC:** ZGC's concurrent collection keeps GC pauses under 1 ms even at multi-GB heap sizes, satisfying N-01. Shenandoah is an acceptable alternative; G1 is not recommended for Topology B/C (G1 pause targets are typically 10–200 ms). In Topology A (single-process development), any GC is acceptable — N-03 is relaxed in Topology A.

**Heap sizing guidance:** Size the heap to hold the pre-allocated pools (`market.matching.order-state-pool-size` × `OrderState` footprint + `market.rfq.max-concurrent-rfqs` × `RfqProcessor` footprint + QFJ session state) with at least 3× headroom for live session data and off-heap structures.

## 7. Topology B/C Deployment: Thread Affinity

For Topology B and C production deployments, the matching thread(s) should be pinned to isolated CPU cores using OS-level CPU isolation. Recommended approach: (1) isolate CPUs in the kernel boot parameters with `isolcpus=N` or `nohz_full=N`; (2) use `taskset -c N java ...` to launch the matching process on the isolated core; (3) within the JVM, use Agrona's `AffinityLock.acquireLock(N)` in the `InstrumentProcessor` thread startup to pin the matching thread to core N. CPU isolation prevents OS scheduler interference and timer interrupts from disrupting the matching thread's latency profile.


### Admin broadcast (market event feed prerequisite)

The market event feed (ADR-037) sees reference-data mutations (instruments, instrument groups,
firms, accounts, sessions, config) only through the admin broadcast queue. Enable it on the
admin-active process in **every** Topology B/C deployment, single-JVM Topology B included (T-0189):

```yaml
market:
  admin:
    broadcast:
      mode: PRIMARY          # the admin-active process writes; relays / standbys use TAILER
      log-path: /var/market/admin-broadcast
```

It is on the admin path only, never the order hot path. The feed reads `log-path` read-only (the
venue plugin's `adminBroadcastDir`). It rebuilds boot-seeded state from the typed admin REST GETs
on every cold start, so the admin REST API must be reachable from the feed
(`adminRestBaseUrl`, plus `adminApiKey` when `market.admin.rest.api-key` or `credentials-path` is set).

## 8. Warm-Up Procedure

JIT compilation does not reach steady state immediately. Without warm-up, the first few minutes of production traffic execute interpreted or partially compiled code, which can exceed the N-01 latency budget.

### Recommended warm-up sequence

1. **Start the process** with the production JVM flags above, including `-XX:+AlwaysPreTouch`.
2. **Send synthetic order flow** for at least 60 seconds at ≥10% of expected peak rate before admitting live clients. Use a dedicated warm-up session (`SenderCompID=WARMUP`) that is excluded from client-facing reporting.
3. **Verify steady-state:** after warm-up, JMH benchmarks (or the built-in latency histogram at `/actuator/metrics/market.matching.roundtrip`) should show p99 ≤ 1 ms before the process is promoted to production.
4. **Gate Logon:** `RecoveryHealthIndicator` already gates Logon until `OrderContextStore` rebuild and event log catch-up complete. Warm-up runs after this gate; the WARMUP session is the first admitted.

### CI / integration test warm-up

Integration tests run in Topology A where N-01 does not apply. No warm-up is required for CI runs.

## 9. Performance Testing Across Topologies (T-0126)

**Going-forward rule: all future MD perf work measures latency *and* throughput on Topology A + Topology B-Relay + Topology C — not just Topology A.**

### Why

Topology A is a single-context in-process test harness. It is the fastest to boot, the easiest to debug, and **not production-representative**. Production runs Topology B (Chronicle Queue relay) or Topology C (Aeron IPC relay), each interposing a relay process between matching and the FIX acceptor. The relay-channel IPC hop is paid on every BookChanged event; it is the load-bearing cost the strategic engine-vs-engine comparisons must measure.

A measurement that compares Engine X vs Engine Y on Topology A only is **apples-to-oranges relative to production**: the engine cost is the variable, but the wire path (no relay hop) is fictional. T-0125 surfaced this when its Topology-A-only Artio-vs-QFJ latency comparison (3 ms vs 8 ms p99) couldn't be projected to production. T-0126 closes the gap by measuring all three topologies.

### What

For any MD path change that touches latency or throughput characteristics — engine swap, dispatch path optimization, codec change, plugin SPI rework, etc. — the perf-IT matrix must include:

| Topology | IT class (latency / throughput) | Driver | What it measures |
|---|---|---|---|
| A | `MarketDataLatencyIT` / `MarketDataThroughputIT` | bridge.onBookDelta (throughput) or end-to-end (latency) | Dispatch → wire path; no relay hop |
| B-Persistence | `MarketDataLatencyTopologyBIT` / `MarketDataThroughputTopologyBIT` | bridge.onBookDelta (throughput) or end-to-end (latency) | Single context with Chronicle Queue durability; no relay hop |
| B-Relay | `MarketDataLatencyTopologyBRelayIT` / `MarketDataThroughputTopologyBRelayIT` | end-to-end (orderEntryClient.send) | Two contexts, Chronicle Queue relay channel — **production-shape** |
| C | `MarketDataLatencyTopologyCIT` / `MarketDataThroughputTopologyCIT` | end-to-end (orderEntryClient.send) | Two contexts, Aeron IPC relay channel — **production-shape** |

The two "Persistence" / no-relay-hop rows are diagnostic — they isolate the dispatch-path cost from the relay-channel cost. The relay-shape rows are the production-comparable measurement.

### How

After the gated install, without `-am`: since parent 0.1.19 every module with tests has the
parent's Failsafe execution, and with `-am` the first upstream module, finding no test that
matches `-Dit.test`, stops the build ("No tests matching pattern", T-0475).

```bash
# Single topology, single IT
mvn -pl market-perf-tests verify -Dskip.perf.tests=false \
    -Dit.test='MarketDataLatencyTopologyBRelayIT' \
    -Djacoco.check.skip=true \
    -Dmarket.perf.latency-taps=true

# All five new T-0126 ITs in one run
mvn -pl market-perf-tests verify -Dskip.perf.tests=false \
    -Dit.test='MarketDataLatencyTopologyBRelayIT,MarketDataLatencyTopologyCIT,MarketDataThroughputTopologyBIT,MarketDataThroughputTopologyBRelayIT,MarketDataThroughputTopologyCIT' \
    -Djacoco.check.skip=true \
    -Dmarket.perf.latency-taps=true
```

The `PERF md.*` log lines are stable across runs and can be parsed out of the build's output for cross-topology tables (market-perf-tests turns Failsafe's console output back on, which parent 0.1.19 turns off; each class's `TEST-*.xml` in `target/failsafe-reports/` holds them too, in `system-out`). The perf-report template at `docs/tech-design/artio-migration/perf-report.md` includes a topology axis as of T-0126; reuse that table shape for future MD perf reports.

### Strategic-decision artifacts

Any perf-driven strategic re-decision (engine swap, dispatch-path change, plugin SPI rework) must show the **Topology A + Topology B-Relay + Topology C** numbers in its supporting ADR amendment. ADRs filed on Topology-A-only data risk repeating T-0125's mis-projection.

### Limitations

- Embedded Aeron MediaDriver in Topology C may not be representative of production Aeron-over-network. Production characterization needs external-driver re-measurement.
- Single-IT-execution numbers carry significant jitter at short measurement windows (30 iters / 5 s). ≥ 3 runs per cell recommended for strategic decisions.
- Throughput ceiling on relay-shape ITs is bounded by matching-engine cost (the driver submits orders through `orderEntryClient` to exercise the relay channel end-to-end). This is the production wire path but caps achievable aggregate rate below the bridge-driven Topology A baseline.
