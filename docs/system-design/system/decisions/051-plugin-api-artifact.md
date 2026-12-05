# ADR 051 — The plugin interfaces are a published artifact with a semantic version of their own, and the venue loads plugins from a directory

**Status:** Accepted (2026-11-29). Decided in T-0413 (#413), which builds it, by the user's
decisions recorded on the issue. It amends ADR 036 and Feature 040 §10.2 (the drop-in route is a
venue setting, not Spring Boot's `PropertiesLauncher`) and Feature 038's deployment notes. The
binary order-entry, market-data feed and drop-copy plugin interfaces (#414, #415, #416) are later
minor versions of the same artifact. Amended by T-0182 (2026-11-30): version 2.0.0 (§2). Amended by T-0487 (2026-12-01): version 3.0.0 (§2). Amended by T-0511 (2026-12-02): version 4.0.0 (§2). Amended by T-0482 (2026-12-04): version 5.0.0 (§2). Amended by T-0483 (2026-12-04): version 6.0.0 (§2). Amended by T-0485 (2026-12-04): version 7.0.0 (§2). Amended by T-0522 (2026-12-04): version 8.0.0 (§2). What §2 says of 1.0.0 plugins
loading, and of a default version, was so until then.

## Context

The venue implements only published standards. Venue protocols (NYSE Pillar's, for the simulator
project's NYSE connectivity plan, soliscode/soliscode-simulator#141) are to be plugins, built in
another repository on the venue's plugin facilities.

What exists: FIX order-entry dialect plugins (Feature 040, ADR 036) and FIX market-data format
plugins (Feature 038), discovered at start-up through the platform's service-provider mechanism on
the venue's own class path and bound to sessions by setting (`market.oe-fix.dialects`,
`market.md-fix.dialects`). Their interfaces live in `market-api`, the venue's shared domain module,
which changes with every venue release. Two things stop a plugin from being built elsewhere:

- **Nothing says which changes a plugin survives.** `market-api` is versioned with the venue
  (0.1.N) and changes freely; a plugin built against one release has no stated right to load on the
  next.
- **A plugin can reach the venue only by rebuilding it.** The venue is one executable jar; Feature
  040 §10.2's drop-in route (Spring Boot's `PropertiesLauncher` with `loader.path`) was never built,
  sits outside the venue's settings and their validation, and cannot be exercised by the in-process
  system tests.

The plugin interfaces use ten of `market-api`'s core types: `Session` (with `SessionType`,
`SessionProtocol` and `RfqRole`), `InstrumentReference` (with `SecurityIdSource`), `PriceScale`,
`FillEvent`, `BookDelta` and `BookChanged`. None uses anything further.

## Decision

### 1. The artifact

A new module, **`market-plugin-api`**, holds the plugin interfaces and every type they use: the
order-entry and market-data FIX plugin packages, the ten core types, and a version declaration
(§2). It depends on nothing but the JDK and the nullness and immutability annotations
`market-api` already uses. **`market-api` depends on it**, so every venue module sees the same types
as before.

The types keep their names and packages (the user's decision). No import changes anywhere, and a
plugin compiled against `market-api` 0.1.30 to 0.1.35 is binary compatible with the artifact. The cost:
the core types' package is split across two jars, and those ten types, like the interfaces, change
only under the compatibility rule.

### 2. The version and the compatibility rule

The artifact has a **semantic version of its own** (`MAJOR.MINOR.PATCH`), independent of the
venue's 0.1.N, and is installed with every venue release under that version.

- **1.0.0** is defined retroactively: the plugin interfaces and core types exactly as `market-api`
  0.1.35 released them. A plugin built against an earlier `market-api` is not a 1.0.0 plugin, though
  it would declare 1.0.0: before 0.1.30 prices were held at another scale (ADR 046), so it would load
  and put wrong prices on the wire. Plugins built before 0.1.30 must be rebuilt. The 0.1.35
  interfaces' documentation itself still gave the old price scale (× 10,000) although the venue
  used `PriceScale`'s; a plugin that followed it was wrong on 0.1.35 as well, and must be fixed,
  not merely rebuilt. By the user's decision (2026-11-29, after Codex asked twice), a plugin that
  declares 1.0.0 still loads without an operator's opt-in: no such plugin exists outside this
  repository, and the warning for a directory plugin declaring 1.0.0 names it.
- **1.1.0** is T-0413's artifact. It corrects the interfaces' documentation of prices (it still
  gave the scale before ADR 046) and adds the version declaration: each plugin interface gets a
  method returning the plugin API version the plugin was built against. Its default answers 1.0.0,
  so a plugin built against 1.0.0, which cannot override it, declares 1.0.0. A plugin built
  against 1.1.0 or later overrides it with the artifact's version constant, which the compiler
  copies into the plugin, so the value is the version the plugin was compiled against, not the
  venue's. Overriding it is an obligation of every plugin built against 1.1.0 or later, stated
  in both interfaces' documentation: a plugin that does not declares 1.0.0 and is loaded on any
  1.x venue, and fails at its first call of a method its venue lacks. The venue logs a warning for
  each plugin from the plugin directory that declares 1.0.0.

- **2.0.0** is T-0182's (2026-11-30), a major version made under the user's directive that nothing
  need stay compatible before the venue's 1.0.0. The order-entry views have types for their codes,
  with the raw values beside them, and say what a dialect does not take (`problem()`). Dialects also
  write the mass cancel report, and have the throttle extension's types. **No order-entry interface has a
  default method,** so a plugin cannot leave one out without knowing. Both plugin interfaces must declare
  `pluginApiVersion()`, and `PluginApiVersion.BASELINE` is gone. So every 1.x plugin, market-data ones
  included, must be rebuilt. One that declares 1.x, does not link or cannot be read as a service
  refuses start-up with a message that says to rebuild it for 2.0.0. The 1.x signature lists are kept
  as they were. No release had it.
- **4.0.0** is T-0511's (2026-12-02; ADR 054, step 1). A trade's id is its log incarnation and its
  number. `OeExecReportView` has `tradeIncarnation()`, with no default, beside `tradeReportId()`, and
  `TradePrintEvent` has `tradeIncarnation()` (default 0) beside `tradeId()`. A FIX dialect writes
  the two as one text of 22 characters where the incarnation is not 0, and the number's decimal as
  before where it is. A plugin built for 3.x would write the number alone, which can repeat after a
  matching shard's log is emptied or restored, so it is refused and must be rebuilt.
- **6.0.0** is T-0483's (2026-12-04). `OeNewOrderView` (and so `OeCancelReplaceView`) has `hasQtyType()`,
  `qtyType()`, `rawQtyType()`, `hasContractMultiplier()` and `rawContractMultiplier()`, with no default, and a
  new enum `OeQtyType` (`UNITS`, `CONTRACTS`, `UNKNOWN`): a dialect reads `QtyType (854)` and
  `ContractMultiplier (231)` and the platform takes the quantities as contracts or refuses the order (Feature
  040 §6.5). A plugin built for 5.x would leave both fields unread, and a quantity of units or of another
  contract size would be taken as the venue's contracts, so it is refused and must be rebuilt.
- **8.0.0** is T-0522's (2026-12-04). The record `Session` has a new component, `gateway` (ADR 057 section 5:
  the gateway that serves the session; 0 or less is read as 1), with a constructor of the twelve components
  before it that gives 1. A new record component is a major change (the table below), so every plugin must be
  rebuilt.
- **7.0.0** is T-0485's (2026-12-04). `OeNewOrderView` (and so `OeCancelReplaceView`) has
  `noTradingSessionsCount()`, `rawNoTradingSessions()`, `tradingSessionIdCount()`, `rawTradingSessionId()`,
  `tradingSessionSubIdCount()`, `rawTradingSessionSubId()` and `tradingSessionsInPlace()`, with no default: a
  dialect reads the `NoTradingSessions (386)` group flat and the platform takes or refuses the order by it
  (Feature 040 §6.6). A plugin built for 6.x would leave the group unread, and an order for the closing
  auction would trade all day, so it is refused and must be rebuilt.
- **5.0.0** is T-0482's (2026-12-04). `OeNewOrderView` (and so `OeCancelReplaceView`) has `hasPriceType()`,
  `priceType()` and `rawPriceType()`, with no default, and a new enum `OePriceType` (`PERCENTAGE`,
  `PER_UNIT`, `DISCOUNT`, `PREMIUM`, `UNKNOWN`): a dialect reads `PriceType (423)` and the platform converts
  the order's prices or refuses it (Feature 040 §6.4). A plugin built for 4.x would leave the field unread,
  and the order's prices would be taken in the instrument's basis whatever the client meant, so it is
  refused and must be rebuilt.
- **3.0.0** is T-0487's (2026-12-01). `OeMassCancelView` has `side()`, with no default, and
  `OeMassCancelSide` says whether `Side (54)` is absent, valid or invalid, so one that cannot be read is
  never taken for both sides. `OeRequestProblem.Kind` has `MALFORMED_FIELD`. Every 2.x plugin, market-data
  ones included, must be rebuilt. One that declares any earlier major version, from 1 on, is now told to be
  rebuilt. Before, only a 1.x plugin was. The 2.0.0 list is kept as it was.

**The rule.** A venue whose plugin API is `M.n.p` loads a plugin that declares `M.m.q` with
`m ≤ n`, whatever `q`. A plugin that declares another major version, or a minor version newer than
the venue's, or a version that is not three dot-separated non-negative integers, **refuses
start-up**, with a message naming the plugin, its format id, the version it declares and the
venue's. A plugin whose classes do not link against the venue's API (it refers to a type or method
the venue lacks, so it fails while it is instantiated or its manifest is read) also refuses
start-up, with a message naming its jar and the venue's API version. Only an enabled plugin's
version is checked: every plugin found is instantiated and its manifest read, to learn its format
id, but one its settings switch off goes no further.

**What each kind of version allows:**

| Change | Version |
|--------|---------|
| Any other change to the artifact's contents that keeps what every element means and does (documentation, a method body's internals) | patch, at least |
| A new type; a new method on an interface that has a default; a new method, constructor or constant on a class or record; the generic signature of a new type or member | minor |
| Removing or renaming a type, method, field or record component; changing a signature (its generic type arguments included), a modifier, a constant's value, or what a type, method, field or value means or does (a unit, a scale, a code's meaning: ADR 046's price scale was such a change); a new enum constant; a new record component; a new method without a default on an interface (a plugin may implement any of them, the views included) | major |

A plugin is compiled against the artifact, so a release that would break one must say so in its
major version. A plugin built for 1.0 may not call a method added in 1.1: it declares 1.0 and the
method is absent from what it compiled against. A plugin built against 1.2 that a 1.1 venue sees
declares 1.2 and is refused rather than failing on its first call of a 1.2 method.

**The check that keeps the rule.** The artifact's tests hold a list of its public signatures per
released version, with generic types and modifiers. The build fails if the current signatures
differ from the list of the current version, if any list of the same major version is not contained
in the current signatures, if a list of the same major and minor is not exactly the current
signatures (a patch changes no signature), if a type in an earlier list of the same major has gained an enum
constant or a record component, or an interface in one has gained a method without a default, or
if the current version differs from the newest list's. A release that changes the API therefore
changes the version and adds a list; a released list is never edited. The check cannot see a
change of behaviour or of meaning: review decides whether one is a patch or a major version. The version is
literal: a build installs the artifact under it, so between releases a local install overwrites
the released jar of the same version, as every venue module's install does.

### 3. The plugin directory

A new venue setting, **`market.plugins.directory`**, unset by default (the user's decision). Unset,
the venue loads plugins from its class path only, as before. Set, at start-up the venue:

- refuses start-up if the path does not exist, is not a directory or cannot be read, if a file in
  it whose name ends in `.jar` cannot be opened as a jar (the class loader would skip it without a
  word, and the plugin would be missing), or if a jar's manifest has a `Class-Path` (the class
  loader would follow it to jars outside the directory, which the venue neither checks nor logs,
  and two processes with the same directory could load different plugins);
- puts every regular file in it whose name ends in `.jar` (not its subdirectories), in name order,
  on one class loader whose parent is the venue's own, and logs each jar;
- discovers the order-entry and market-data FIX plugins through that class loader, so they come
  from the class path and from the directory; a jar in both is loaded once, from the class path.

The parent is asked first, so a jar in the directory cannot replace a venue class: a plugin jar
that bundles its own copy of the plugin API is harmless, its copy unused. The jars share one class
loader, so two plugins with conflicting dependencies still collide (Feature 040 §10.5's caveat
stands). The class loader is closed when the venue stops, after the plugins' `stop`.

The setting applies wherever the plugin registries are built: the main venue process in every
topology and role, and the market-data relay process. Every process of a venue must be given the
same jars (Feature 038 §4's and Feature 040 §10.5's invariant).

Only the FIX plugin interfaces are part of the plugin API; the SBE market-data plugin interface is
still the market-data module's own, so SBE plugins are not discovered in the directory until #415
moves them into the artifact. A jar in the directory that declares an SBE plugin is logged with a
warning saying so.

## Consequences

- Order entry gave every session the default dialect (`market.oe-fix.default-dialect`) until
  per-session binding was built (T-0181); since then an order-entry plugin is put to use by making
  it the default, or, with `OE_DIALECT_NEGOTIATION`, by mapping a session to it in
  `market.oe-fix.dialects` (ADR 036, Amendment 2).

- A plugin built in another repository depends on `com.soliscode:market-plugin-api:4.0.0` (or any
  2.x it needs), compiles against nothing else, and is deployed by putting its jar in the venue's
  plugin directory and naming its format id in the settings (the default dialect for order entry,
  per session for market data).
- A change to `Session`, `InstrumentReference` or another of the ten core types now needs the
  version rule's care; a breaking one is a major version and refuses every plugin built before it.
- The split package is legal on the class path and invisible to callers, but it rules out the
  Java module system for these two jars without a rename (a major version).

## Rejected

- **New package names** (`com.soliscode.market.plugin.*`): clean packages, but every plugin built
  today breaks and about 250 files' imports change, while the core types are bound just the same.
- **The plugin API's own view types instead of the core types:** the core types would stay free to
  change, at the cost of adapters on every plugin call, the hot path included.
- **The venue's version (0.1.N) as the API's:** it says nothing about the API, and under semantic
  versioning 0.x allows a break at any release.
- **Starting at 1.0.0:** no older version would exist, so nothing could show a plugin built against
  an older version loading.
- **Spring Boot's `loader.path`:** a launcher property outside the venue's settings and their
  validation, which in-process tests cannot exercise.
- **A per-plugin class loader:** isolates plugins' dependencies, but needs rules for what each sees
  of the venue; Feature 040 §10.5 leaves it as a later extension.
