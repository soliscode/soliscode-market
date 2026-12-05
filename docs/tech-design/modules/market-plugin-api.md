# market-plugin-api Module Design

> Java design for `market-plugin-api` (T-0413, [ADR 051](../../system-design/system/decisions/051-plugin-api-artifact.md)): the plugin interfaces as a published artifact with a version of their own (`0.1.n` until its 1.0, T-0585), and how `market-app` loads plugins from a directory. A plugin built in another repository compiles against this artifact alone.

**Artifact:** `com.soliscode:market-plugin-api:0.1.0`. **Packages:** `com.soliscode.market.api` (the core types below), `com.soliscode.market.api.fixoe.spi`, `com.soliscode.market.api.fixmd.spi`, `com.soliscode.market.api.fixmd.spi.events`, `com.soliscode.market.api.plugin`.

---

## 1. Contents

| Package | Types |
|---------|-------|
| `com.soliscode.market.api.fixoe.spi` | The order-entry FIX dialect interface (`OeFixFormatPlugin`), its manifest, capabilities, start-up context, request sink, views, code types and throttle extension (Feature 040, ADR 036) |
| `com.soliscode.market.api.fixmd.spi`, `.events` | The market-data FIX format interface (`MdFixFormatPlugin`), its manifest, start-up context, merged dictionary, request view, reject reasons and events (Feature 038) |
| `com.soliscode.market.api` | The ten core types the interfaces use: `Session`, `SessionType`, `SessionProtocol`, `RfqRole`, `InstrumentReference`, `SecurityIdSource`, `PriceScale`, `FillEvent`, `BookDelta`, `BookChanged` |
| `com.soliscode.market.api.plugin` | `PluginApiVersion`: the version constants (§2) |

Every type keeps the package it had in `market-api`, so the move changes no import. `market-api` depends on the module (compile scope). The module's dependencies are `jspecify` and `error_prone_annotations`, as `market-api`'s were, and it carries the `.errorprone` marker file, so ErrorProne and NullAway check it.

**The split package.** `com.soliscode.market.api` is in both jars. Its `package-info` (`@NullMarked`) stays in `market-api` alone, since a second `package-info.class` would fail the enforcer's `banDuplicateClasses` in every dependent module; each of the ten types is annotated `@NullMarked` itself, so a plugin compiled against this jar alone sees them null-marked. The three moved `spi` packages take their `package-info` with them.

`market-api`'s module constraints (no framework, no I/O, no business logic) hold here too, and one more: nothing in this module may refer to a type outside it. The compiler enforces it, since the module does not depend on `market-api`.

**Price documentation (1.1.0).** The Javadoc of `BookDelta`, `BookChanged`, `FillEvent`, `SnapshotEvent`, `TradePrintEvent`, `OeExecReportView` and `OeNewOrderView` (every type in the module that mentioned 10,000) still gave prices as fixed-point × 10,000, the scale before ADR 046; it now refers to `PriceScale` (× 10⁹).

## 2. The version

The module's POM has a literal `<version>0.1.0</version>` (T-0585: `0.1.n` until the API's 1.0, `n` raised by one at most between venue releases and only when the API changes; ADR 051 §2); the rest of market stays on `${revision}`. The root POM's `market-plugin-api.version` property names the same version for the dependency management entry `market-api` uses. `release.sh` installs the artifact with every release, under its version; a local install between releases overwrites the jar of the same version (ADR 051 §2).

**How a plugin project gets it.** Market's artifacts are not deployed to a remote repository (`CLAUDE.md`, "Releases"). A plugin project on the same machine as market (the simulator's) resolves `com.soliscode:market-plugin-api:0.1.0` from the local Maven repository, where every release installs it. On another machine: check out market at a release tag that carries the version (`RELEASES.md` names the release in which each plugin API version first shipped; the module's POM at a tag has its version) and run `mvn -pl market-plugin-api -am install -DskipTests` there, which installs the root POM and the artifact. The artifact's POM has market's root POM as its parent, so the root POM must be installed with it. Its Javadoc is on the members-only Javadoc site with the rest of the venue's.

```java
public final class PluginApiVersion {
    /// The version of the plugin API this artifact is: copied into a plugin when it is compiled.
    public static final String CURRENT = "0.1.0";
}
```

0.1.0 (T-0585) is 8.0.0 renumbered, with the same signatures. Since 8.0.0 (T-0522, ADR 057 section 5) the record `Session` has a 13th component, `gateway` (the gateway that serves the session, read as 1 when 0 or less), with a constructor of the 12 before it that gives 1. Since 7.0.0 (T-0485, Feature 040 §6.6) `OeNewOrderView` also has `noTradingSessionsCount()`, `rawNoTradingSessions()`, `tradingSessionIdCount()`, `rawTradingSessionId()`, `tradingSessionSubIdCount()`, `rawTradingSessionSubId()` and `tradingSessionsInPlace()`, with no default: a dialect reads the `NoTradingSessions (386)` group flat, and the platform checks its shape and values. Since 6.0.0 (T-0483, Feature 040 §6.5) `OeNewOrderView` also has `hasQtyType()`, `qtyType()` (`OeQtyType`), `rawQtyType()`, `hasContractMultiplier()` and `rawContractMultiplier()`, with no default: a dialect reads `QtyType (854)` and `ContractMultiplier (231)` as sent, and the platform takes the order's quantities as contracts or refuses it. Since 5.0.0 (T-0482, Feature 040 §6.4) `OeNewOrderView` has `hasPriceType()`, `priceType()` (`OePriceType`) and `rawPriceType()`, with no default: a dialect reads `PriceType (423)` as sent, and the platform converts the order's prices or refuses it. Since 4.0.0 (T-0511, ADR 054 step 1) a trade's id is its log incarnation and its number: `OeExecReportView.tradeIncarnation()` (no default) beside `tradeReportId()`, and `TradePrintEvent.tradeIncarnation()` (default 0) beside `tradeId()`. A FIX dialect writes them as one text, `VenueIds.tradeId` in `market-api` (22 characters), where the incarnation is not 0; the built-in dialects do it in `OeFixFields.tagTradeId` and `AbstractStandardMdFormatPlugin.encodeTradePrintBody`. Since 3.0.0 the order-entry contract also says (T-0487, ADR 036 amendment 4) that `encode*Body` methods run on several threads, possibly at once, and must be thread-safe, that their views are valid only during the call, and what `OeMassCancelView.problem()` must refuse. The Javadoc of `OeFixFormatPlugin` and `OeMassCancelView` has the rules.

Both plugin interfaces have, since 2.0.0 with no default:

```java
/// The plugin API version this plugin was built against: `return PluginApiVersion.CURRENT;`. The
/// compiler copies the constant into the plugin.
String pluginApiVersion();
```

The interfaces' class Javadoc states the obligation too. (In 1.1.0 it had a default, 1.0.0, from `PluginApiVersion.BASELINE`, which 2.0.0 removed.) The in-tree plugins return `CURRENT`: `Fix44OeStandardPlugin`, `Fix50Sp2OeStandardPlugin`, and `AbstractStandardMdFormatPlugin`, the base of the FIX 4.4 and FIX 5.0 SP2 market-data plugins. The platform's proxies (`SafeOePluginProxy`, `SafePluginProxy`) pass it through.

`PluginApiVersionTest` reads a filtered test resource (`plugin-api-version.properties`, the only test resource filtered, so the signature lists never pass through a filter: `${project.version}` and the root POM's `${market-plugin-api.version}`) and checks that `CURRENT`, the module's Maven version and the root property are one version, so `market-api` cannot resolve a stale artifact after a bump, and that `CURRENT` is `0.1.n`.

### 2.1 The signature list and the anchor

`src/test/resources/plugin-api/<CURRENT>.signatures`, the one list (T-0585 removed those of 1.0.0 to 8.0.0; git has them), one line per public or protected element of each public type in the module, sorted:

```
type public abstract interface com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin
method com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin#encodeExecutionReportBody(com.soliscode.market.api.fixoe.spi.OeExecReportView,byte[],int):int public abstract
method com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin#pluginApiVersion():java.lang.String public default
method com.soliscode.market.api.fixoe.spi.OeStartupContext#pluginConfig():java.util.Map<java.lang.String, java.lang.String> public abstract
field com.soliscode.market.api.fixoe.spi.OeCodes.SIDE_BUY:int public static final =1
enum-constant com.soliscode.market.api.fixoe.spi.OeExecType.NEW #0
record-component com.soliscode.market.api.fixoe.spi.OePluginManifest.formatId:java.lang.String
...
```

Types (kind, modifiers, generic supertypes and type parameters, and for a sealed type what it permits), constructors, methods (generic parameter and return types and type parameters; `abstract`, `default` or `static`; the other modifiers), fields (generic type, modifiers, and the value of a compile-time constant, which a plugin's class file holds a copy of), enum constants with their ordinals and record components with their positions. Synthetic and bridge members are left out, and so is the value of `PluginApiVersion.CURRENT`, which changes with every version by design.

`PluginApiSignaturesTest` reads the module's classes from its own class-path entry, writes them to `target/plugin-api-<CURRENT>.signatures` (to copy in), and fails when:

1. the lists directory holds anything but `<CURRENT>.signatures`;
2. the current signatures are not exactly that list;
3. against the last venue release (`ReleasedPluginApi`: the newest `v0.1.N` tag by number from `git -C <module> tag -l 'v0.1.*'`, as `release.sh` finds it, then `git show <tag>:<path>` for the tag's `PluginApiVersion.CURRENT` and its list; a version file whose `CURRENT` cannot be read, or a missing list, fails): `CURRENT` is the release's version but the signatures are not the release's list, or `CURRENT` is neither the release's version nor its `n` plus one. After a release that declared no `0.1.n` (v0.1.35, before the module existed) `CURRENT` must be 0.1.0. A build that cannot run git or finds no tag fails.

The tag is not part of a change, so rewriting the list in place under a released number fails check 3. `release.sh` runs `PluginApiSignaturesTest` before it makes its tag (its install skips unit tests), so a branch merged after a release it did not see is caught when the next release is made. `ReleasedPluginApiTest` checks the rule against a git repository it makes, with release tags. Between two releases the first API change raises `n` and later ones keep it. What no check sees (a change of meaning, a `@Nullable`, a default method's body) is review's to judge (ADR 051 §2). A Javadoc fix changes no line.

The value of `PluginApiVersion.CURRENT` is not in the list, so 8.0.0's list and 0.1.0's are the same lines.

## 3. Loading plugins (market-app)

`PluginsProperties` binds `market.plugins` (`directory`, a string read as a file-system path, never as a class-path resource; unset or blank by default). `PluginClassLoaderConfiguration` enables it itself (`@EnableConfigurationProperties`), since the relay process lists its configuration-properties classes explicitly, and has one bean, `PluginClassLoader` (a small `Closeable` holder, so no bean of type `ClassLoader` competes with Spring's own), destroyed by `close()`:

- `directory` unset: the holder's loader is the configuration's own class loader, and `close()` does nothing.
- set: `Files.isDirectory` and `Files.isReadable`, else `IllegalStateException` naming `market.plugins.directory` and the path (start-up fails). Every regular `*.jar` directly in it, sorted by file name, is opened as a `JarFile` (one that fails, or whose manifest has a `Class-Path` attribute, refuses start-up, naming it), logged at INFO, and given as a `URL` to one `URLClassLoader` whose parent is the configuration's class loader. A directory with no jar is logged at INFO. A jar with a `META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin` entry is logged at WARN: SBE plugins are not discovered there (ADR 051 §3, #415). `close()` closes the loader.

`OeFixConfiguration` and `MdFixConfiguration` both `@Import` it (the relay process imports `MdFixConfiguration` explicitly) and discover through `PluginDiscovery.discover(<interface>, pluginClassLoader, <manifest reader>)`. It iterates `ServiceLoader.load(<interface>, loader)` and reads each manifest; a `ServiceConfigurationError` or `LinkageError` there refuses start-up with an `IllegalStateException` naming the provider (where `ServiceLoader` says it), the jars of the plugin directory, and the venue's API version, with the error as its cause. The registries depend on the holder, so Spring destroys them, and the plugins' `stop()` runs, before the loader closes.

`PluginApiCompatibility.check(formatId, plugin)` runs on every enabled plugin before it reaches its registry: it calls `pluginApiVersion()` (a `LinkageError` is refused as above) and throws `IllegalStateException` (start-up fails) unless the answer equals `PluginApiVersion.CURRENT` (T-0585: no other version loads before the API's 1.0). Every refusal, for a version older, newer, `null` or malformed, for a plugin that does not link, or one that cannot be read as a service, has one text: `Start-up refused. Plugin <name or jar> does not work with plugin API 0.1.0: <cause>. Rebuild it for API 0.1.0.` For a declared version the name is `'<format id>' (<class>, <jar>)` and the cause `it declares plugin API version <declared>`. Each plugin loaded is logged at INFO with its format id, jar and declared version.

An order-entry plugin from the directory is used by naming it in `market.oe-fix.default-dialect`, or, with `OE_DIALECT_NEGOTIATION`, by mapping a session to it in `market.oe-fix.dialects` (T-0181, `OeFixConfiguration`'s class comment).

## 4. Tests

| Test | Module | What |
|------|--------|------|
| `PluginApiVersionTest`, `PluginApiSignaturesTest` (with `ReleasedPluginApi`) | market-plugin-api | §2, §2.1 |
| `Fix44OeWireParityTest` (existing), a decode test of a non-zero limit price | market-session | the inbound price the standard dialect gives the platform is at `PriceScale`, as `OeNewOrderView` now documents |
| moved: `SecurityIdSourceTest`, `PriceScaleTest`, `PluginManifestTest`, `OeDecimalsTest`, `OePluginManifestTest`; split: the parts of `SessionTest` and `InstrumentReferenceTest` that use only the moved types (the parts that use `SessionUpdate` or `Instrument` stay in market-api) | market-plugin-api | as before, plus what the module's coverage gates (line and per-method) need, `InstrumentReference.problems()` among them |
| `PluginApiCompatibilityTest` | market-app | the rule (T-0585): the venue's own version loads; an older, a newer, a `null` and a malformed version refuse, with the exact message |
| `PluginClassLoaderConfigurationTest` | market-app | unset; a missing path, a file, an unreadable directory, a corrupt jar, a jar with a manifest `Class-Path` refuse; an empty directory; jars only, in name order, subdirectories ignored; a provider in a jar is found; the SBE warning; close |
| `PluginDiscoveryTest` | market-app | a provider that fails to link refuses start-up with the message; a disabled plugin's version is not checked |
| `OeFixConfigurationTest`, new `MdFixPluginDiscoveryTest` | market-app | a plugin declaring another version (older or newer) refuses start-up and is told to be rebuilt |
| a relay context test | market-app | `MarketDataRelayApplication`'s context starts with `market.plugins.directory` set |
| `ExternalPluginSystemTest` (ForkGroup3) | market-system-tests | §5 |

Both modules' coverage minimums (`jacoco.minimum.coverage`) are measured again after the move: `market-api`'s was 0.7551 against 0.75.

## 5. The plugin built outside the venue's modules

`market-system-tests/src/test/resources/external-plugin/` holds a jar, `external-oe-plugin.jar`, beside its source (`src/`, no Maven source root includes it) and the script that built it (`build.sh`). The script compiles the source with `javac --release 25 -classpath market-api-0.1.35.jar` (from `~/.m2`, only that jar on the class path) and packs the classes and the service file. `market-api` 0.1.35 is plugin API 1.0.0 by definition (ADR 051 §2), so the jar is a plugin built for an older major version, with no `pluginApiVersion()`. Since 2.0.0 it is refused (T-0182). It is committed, not built by the test, so that the test has class files compiled against 1.0.0 and does not depend on 0.1.35 being installed.

The plugin (`com.example.externaloe.ExternalOePlugin`, format id `external.fix.4.4.oe`) finds the venue's dialect with format id `fix.4.4.oe.standard` through the plugin API (`ServiceLoader.stream()` over its own class loader, by provider type, skipping itself, so it does not instantiate itself again) and delegates to it. Every execution report it encodes goes through a `java.lang.reflect.Proxy` of `OeExecReportView` that forwards every method to the platform's view (methods added in later versions included) except `hasText` and `text`, which answer `true` and `external plugin`: the report's `Text (58)` is replaced, never repeated.

**A plugin built against the published artifact.** The test also compiles, at run time with the JDK's compiler (`javax.tools`), a second source beside the first (`src-current/`: `com.example.externaloe.CurrentOePlugin`, format id `external.current.fix.4.4.oe`, the same delegation, `Text (58)` = `external plugin 1.1`), with `-classpath` naming **only the installed `market-plugin-api` jar** (found through `PluginApiVersion`'s code source, which in the system tests is the jar in the local Maven repository; the test fails if it is a directory). It overrides `pluginApiVersion()` with `PluginApiVersion.CURRENT`. So the published artifact alone is enough to compile a plugin, and a plugin declaring the current version loads.

`ExternalPluginSystemTest` copies the jar into a temporary directory and starts a venue with `market.plugins.directory` naming it: start-up is refused, and says to rebuild the plugin for the current version. A second test starts a venue with the plugin compiled against the published artifact as `market.oe-fix.default-dialect`, logs on, and sends an order: the plugin is loaded from the directory, at the current version (3.0.0), and used.

## 6. Documents the change updates

Already in step with ADR 051: Feature 040's `requirements.md` (Rule DEP-1) and `design.md` §10.2 and §10.5, ADR 036's consequences, Feature 038's `design.md` (class-loader isolation) and `_index.md`. With the code: `docs/tech-design/modules/market-api.md` (what moved out), `build-and-test.md` §2 (the module graph and table), `CLAUDE.md`'s module table, `market-settings-scope.yml` and the regenerated `settings.md` (`market.plugins.directory`: the main venue process in every topology and role, and the market-data relay process), and `RELEASES.md` under "Unreleased".
