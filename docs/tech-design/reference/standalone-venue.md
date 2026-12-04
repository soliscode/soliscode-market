# Running a single-process venue from outside the project

T-0257. How another program (an orchestrator, the simulator, a script) starts a Topology A venue (one process, in memory) from its executable jar, knows when it is ready, and stops it. `StandaloneVenueSystemTest` does exactly this and is the reference.

## The jar

Use a release, not the snapshot (T-0263): `~/.m2/repository/com/soliscode/market-app/0.1.N/market-app-0.1.N-boot.jar`, or `com.soliscode:market-app:0.1.N:jar:boot`. `RELEASES.md` lists what changed for callers between releases.

## The command

```bash
java --enable-preview \
     --sun-misc-unsafe-memory-access=allow \
     -XX:+EnableDynamicAgentLoading \
     --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
     --add-opens java.base/jdk.internal.misc=ALL-UNNAMED \
     --add-opens java.base/sun.nio.ch=ALL-UNNAMED \
     --add-opens java.base/java.lang.reflect=ALL-UNNAMED \
     --add-opens java.base/java.lang=ALL-UNNAMED \
     -jar market-app-0.1.N-boot.jar \
     --spring.config.additional-location=file:/path/to/venue.yml
```

- JDK 25. The flags are those Agrona, Aeron and Artio need; leave none out.
- No profile is needed: the venue's topology defaults to `SINGLE_PROCESS`, which activates Topology A and its roles (`-Dmarket.topology` or the `MARKET_TOPOLOGY` variable choose another).
- `--spring.config.additional-location` adds the caller's file on top of the jar's own `application.yml`; any `market.*` key can also be given on the command line as `--market.…=…`.
- Give the heap room: about 250 MB idle for 100 instruments and a 100,000-order pool ([instrument-configuration.md](instrument-configuration.md)); `-Xmx1g` is ample.

## The configuration file

What a venue needs beyond the jar's defaults. Everything here was needed for the reference test to start and trade.

```yaml
spring:
  config:
    import: classpath:application-features-full.yml   # (1)
market:
  order-entry:
    port: 9880                                         # (2)
  market-data:
    port: 9881
    depth: 5
  readiness-file: /path/to/run/market.ready            # (3)
  risk:                                                # (4)
    max-net-long-position: 1000000000
    max-net-short-position: 1000000000
    max-gross-position: 2000000000
    max-daily-qty: 1000000000
    max-daily-notional: 1000000000000000
    max-order-notional: 1000000000000000
  trading-schedule:
    timezone: America/New_York                         # (5)
  instruments:                                         # (6)
    - { id: 1, symbol: AAPL, tick: "0.01", lowest-price: "10", highest-price: "1500",
        min-qty: 1, max-qty: 1000000, lot-size: 1, shard: 0 }
  firms:                                               # (7)
    - name: "Firm A"
      id: 1
      sessions:
        - { target-comp-id: CLIENT1, heartbeat-interval: 30, cancel-on-disconnect: false,
            allowed-instruments: "*" }
  sessions:
    acceptor-comp-id: MARKET                           # (8)
    list:
      - { target-comp-id: MDCLIENT1, heartbeat-interval: 30, cancel-on-disconnect: false,
          session-type: MARKET_DATA }
```

1. **The feature catalog.** A venue enables no order type, time in force or market-data feature unless its catalog lists it, and refuses every order ("Feature ORDER_TYPES.LIMIT is not enabled"). The jar ships `application-features-full.yml`, which enables everything implemented; or list `market.features.*` yourself (Feature 034).
2. **Ports.** The order-entry and market-data FIX acceptors. Give a port as `0` and the venue binds a free one and reports it when it is ready (T-0270; "Ports" below).
3. **Readiness** (below). Optional; without it the venue only logs `VENUE_READY`.
4. **Risk limits.** The venue refuses to start if `max-net-long-position`, `max-daily-qty` or `max-order-notional` is not positive ("typed key 'risk.max-net-long-position' failed baseline validation"); set them, and the others, high when a scenario does not test them. See Feature 004, "The Limits a Participant Meets".
5. **Trading hours.** The venue trades only inside its schedule (default: open 09:30 with its opening auction, close 16:00 with its closing auction, post-close until 16:30, in this zone, on the trading days of the venue's calendar), and a venue started outside it comes up closed (T-0242). `market.trading-scheduler.publish-market-open-on-start: true` opens the market-wide gate at start instead of at the first scheduled open. For a venue that trades around the clock, set `market.trading-schedule.mode: CONTINUOUS` (or `schedule-mode: CONTINUOUS` on one instrument). The market is then open and the instruments are `CONTINUOUS` from start whatever the time, with no auction, no close and no end of day unless an operator runs one (`POST /admin/end-of-day`) or (T-0248) the venue has an administrative cut: `market.eod.trigger: ADMIN_CUT` with `market.eod.admin-cut-time: "HH:mm"` runs it at that time on each trading day, in the venue's zone, while trading goes on (Feature 029 Rule EOD-1a), and good-till-date orders expire at their own time (Feature 016 Rule PH-15, T-0256).
6. **Instruments.** `tick`, `lowest-price` and `highest-price` are decimal strings; the raw-unit `tick-size`, `min-price` and `max-price` are refused (ADR 046): [instrument-configuration.md](instrument-configuration.md).
7. **Firms and their order-entry sessions.** One firm per participant lets every participant trade with every other whatever the self-match-prevention settings (Feature 001); participants in one firm may be stopped from trading with each other.
8. **The acceptor's CompID and the market-data sessions.**

**Settings in the system tests' profiles that a caller does not want:** `market.testing.reset-enabled` (lets a test wipe the venue), `market.clock.*` and the `VenueTestClock` JVM properties (a fixed test clock), `market.artio.external-driver` / `aeron-directory` (a media driver shared with the test), `market.artio.market-data.sole-library: false` (lets in-JVM test clients use the venue's market-data engine), and the low limits and small pools some profiles set on purpose.

**Keys a generator may rely on:** `market.instruments[]`, `market.firms[].sessions[]`, `market.sessions.acceptor-comp-id`, `market.sessions.list[]` (market-data sessions), `market.order-entry.port`, `market.market-data.port`, `market.drop-copy.*`, `server.port`, `market.eod.trigger`, `market.eod.admin-cut-time`, `market.readiness-file`, `market.work-dir`, `market.persistence.session-path`, the limits under `market.pre-trade.*` and `market.risk.*`, `market.trading-schedule.*`, `market.features.*`. A change to any of them, or to what a venue does with them, is listed under "Caller-visible changes" in `RELEASES.md` for the release that makes it.

## Ports

Four keys set the ports a venue listens on:

| Key | What listens | Default |
|---|---|---|
| `market.order-entry.port` | the order-entry FIX acceptor | 9876 |
| `market.market-data.port` | the market-data FIX acceptor | 9877 |
| `market.drop-copy.port` | the drop-copy FIX acceptor, where `market.drop-copy.enabled: true` | 9879 |
| `server.port` | the HTTP server (admin REST API, health) | 8080 |

**Port 0 (T-0270).** Give any of them as `0` and the venue binds a free port the operating system chooses, then reports the ports it bound in the readiness file and the `VENUE_READY` line (below). Choosing a port in the caller, releasing it and passing it in leaves a moment in which another process can take it; port 0 does not. A caller that starts several venues on one machine should use it.

`0` is refused at start-up, naming the key, where the process binds the port only after it reports itself ready, and so could not report the port: `market.order-entry.port` on a cold-spare session process (Topology D, which binds when it takes over), and `market.market-data.port` on a market-data process of a scaled-out layer (which binds while it holds a slot). The venue exits with `market.order-entry.port=0 is not supported here: …`. Neither applies to a single-process venue.

**A port another socket holds on `127.0.0.1`.** The acceptors bind `0.0.0.0` (`market.artio.engine.acceptor-bind-host`) with `SO_REUSEADDR`. On macOS, a socket another process has bound to `127.0.0.1` on the same port (bound, not listening) does not stop the bind, and connections to `127.0.0.1` then reach that socket instead of the venue (`localhost` over IPv6 still reaches it). Port 0 avoids this: the port the system chooses is free on every address.

## Ready

The venue is ready when it can take logons and serve them: the application has started (including its start-up end-of-day catch-up), every Artio library is connected to its engine, and the order-entry acceptor has finished recovery. Then it logs

```
VENUE_READY: order-entry-port=9880, market-data-port=9881, http-port=8080 (readiness file /path/to/run/market.ready)
```

and writes the readiness file, atomically:

```
ready=true
pid=12345
order-entry-port=9880
market-data-port=9881
http-port=8080
since=2026-10-14T19:29:46.389Z
```

The ports are those the venue bound: for a port given as `0`, the one it chose. `drop-copy-port` follows `market-data-port` where drop copy is enabled, and `http-port` is there when the venue has an HTTP server. Read the lines by key, not by position: later releases may add some.

The file is deleted when the venue begins to stop, and at start-up if an earlier run left it, so its presence means a venue that takes logons. If the conditions do not hold within `market.readiness-timeout-seconds` (default 60), the venue logs `VENUE_NOT_READY` and writes no file. A port that accepts connections is not a readiness signal: the acceptors bind before recovery is complete.

**After a logon.**

- *Market data:* a request sent right after the Logon reply is served. The market-data engine hands each session to its library at logon (`market.artio.market-data.sole-library`, default `true`; T-0257).
- *Order entry:* an order or any other message sent right after the Logon reply is processed or refused, never dropped (T-0325). The engine hands a new session to its library just after the Logon reply; the library has the engine replay what arrived since the Logon as it takes the session, from the engine's inbound message log. A client need not check order entry with a first request before it trades.
- *Order entry, after a stall:* an order sent while the venue's process is paused or its order-entry library does not poll for longer than the engine's reply timeout (10 s) is processed once, never dropped (T-0456). The engine holds the session meanwhile and replays what the library has not taken when it hands the session back; if it cannot, the venue asks the client for the rest with a `ResendRequest`, so a client must answer one (resending its orders with `PossDupFlag=Y`). A report the venue makes on the session meanwhile (a fill of a resting order, say) waits until the library holds the session again, and is sent then, in order (T-0469); from 2 s into a stall the venue's messages wait, at most 60 s.

**Sequence numbers across logons (T-0237).** Order-entry sessions keep their sequence numbers across logons within a trading day, as at an exchange. A report made while the participant was logged off (a fill of a resting order, an expiry, a cancel) is kept for it. When the participant logs on again continuing its numbers, the venue's Logon is above the number the participant expects, and the participant's `ResendRequest` fetches the missed reports, marked `PossDupFlag=Y`, with their original `ExecID`s.

- **Starting afresh.** A Logon with `ResetSeqNumFlag=Y`, or at `MsgSeqNum=1`, starts the session afresh and gives the missed reports up. A client that logs on that way every time works as before, and receives nothing it missed.
- **Across restarts.** The numbers and the kept reports survive a restart when the session state is kept: `market.persistence.session-path: /path/to/sessions`, a directory of the process's own. Without it, they live in the working files, for the process's life. (A venue whose matching runs as a cluster is not a standalone venue, and does otherwise: its order-entry sessions start again at 1 after each start of the order-entry process, and it sends the missed reports again itself. `api-contracts.md`, "Order entry on a matching cluster".)
- **Each end of day** the numbers start again at 1. A logged-on client is sent a Logon with `ResetSeqNumFlag=Y`. A logged-off one logs on at 1 and is resent what was made for it since. Reports from before the end of day that it had not fetched are no longer offered.

**FIX 5.0 SP2 order entry, and moving a participant between FIX versions (T-0182, ADR 052).** FIX 4.4 is the default. To use SP2, set `market.oe-fix.default-dialect: fix.5.0sp2.oe.standard`, or map a participant with `market.oe-fix.dialects.<CompID>` (which needs `OE_DIALECT_NEGOTIATION` in `market.features.session-layer`). The client logs on with `8=FIXT.1.1` and `1137=9`. (Until T-0513, SP2 was not supported with session replication; session replication is removed, and every process has both versions.)

- **A session for each version.** Each version a participant has used has a session of its own, with its own numbers and kept reports.
- **To move a participant:**
  1. While it is still on the old version, close its orders, and wait until the venue has reported that they are closed.
  2. Have the client log on and collect its reports. It cannot collect them in the new version. It can do so later only if it is moved back, and goes on with its old numbers.
  3. Change its mapping, or the default, in every process, and restart. Its first Logon in the new version is at 1.
- **A start-up refused with "has ... open order(s) and a saved ... session":** a participant was moved with orders open. Nothing has been sent or lost. Change its dialect back, restart, and do the steps above. The log's `Move check` lines have the order ids. An order that matching never received (#405) stays open after a crash, and a cancel does not close it. It blocks its participant's move until #405 is fixed.
- **What that check does not cover.** It needs both `market.persistence.enabled` and `market.persistence.session-path`. It looks only at open orders, not at RFQ, or at later reports on closed orders, such as busts. A participant can be moved **back** to a version it has a session in even with open orders. The client must then go on with its old numbers: `141=Y` always gives up the reports made before that Logon, and so does a Logon at 1, unless an end of day has reset that session since it was last logged on. A cold spare makes no check, so do not move anybody at a takeover.
- **If the sessions are lost** (there is no `session-path`, or the store was emptied), reports not yet collected cannot be resent. A client can ask for its open orders with `OrderMassStatusRequest (35=AF)`, with no `Symbol` for all of them, and can use drop copy.
- **Start-up refused because of the session store** ("has data but no session-format marker", "has format ..."): the saved sessions have another key format. Clearing them loses the sequence numbers, the reports not collected, the last daily reset's date, and which sessions await a first Logon. **If this is the upgrade to this release, go back to the old release first,** with its plugins and the store as it is, and do the steps in `RELEASES.md` from the start. In order, they are:
  1. When trading has ended, and **before** the end-of-day run, have every client log on, collect its reports, and stay logged on through the run. The run starts the sessions again at 1, and reports from before it are then no longer offered.
  2. Finish **all** end-of-day reports. Then have clients collect whatever was made since the run.
  3. Stop the venue, and rebuild every plugin for the new plugin API.
  4. Move `engine`, `archive` and `sequence-resets` out of `session-path` **together**. Do not delete them, and leave `fixp`, which is not affected.
  5. Start the new release before trading. Every FIX order-entry client starts at 1, and clients with good-till orders must log on before trading starts. Never start an older release on the new store.
- **Suspended orders (`ExecInst (18) = S`) are never closed, until #496,** not even by a cancel. One counts as open, so it stops its participant from being moved.
- **When the port opens.** Where saved orders are recovered, the order-entry port opens only once they are recovered and the check has passed. Until then, connections are refused. After that, Logons, and FIXP's Establish, are still refused until recovery is complete.
- **Drop copy** uses the drop-copy port only, over FIX 4.4. Its Logon on the order-entry port is refused, with a WARN in the log. Any other participant's Logon on the drop-copy port is refused in the same way, so a client that sends orders there must move to the order-entry port.

## Stopping

Send `SIGTERM`. The venue removes the readiness file first, logs its FIX sessions out, stops its threads and exits; the JVM's exit status is 143 (128 + SIGTERM). An idle venue stops in under a second; the reference test allows 30 seconds, and a caller should wait that long before `SIGKILL`. An in-memory venue writes nothing a caller must wait for. With persistence or settlement configured, its logs and settlement files are complete when the process has exited.

**Working files (T-0262).** The venue's Artio and Aeron working files are its media driver's Aeron directory, a log directory and a monitoring file for each FIX engine, and a monitoring file for each FIX library. By default they go in the temporary folder (`java.io.tmpdir`) under unique names, and the venue removes them when it stops. Set `market.work-dir: /path/to/run/venue-work` to put them all under one directory instead. The venue creates the directory if it does not exist and removes what it put there when it stops, along with the directory itself if the venue created it. A venue killed with `SIGKILL`, or one that loses its media driver, cannot remove them: delete the directory before starting it again. Persistence, settlement and drop-copy directories, and the order-entry session state (`market.persistence.session-path`, T-0237), are separate settings, not working files, and are not removed.

A venue whose machine sleeps for longer than `market.artio.driver-timeout-seconds` (default 60) stops itself on waking (exit status 134): Aeron declares its driver dead. Raise the timeout on a development machine if that matters.

## Feature 036's orchestrator

Not needed for one process on one machine. It starts role-split venues (Topology B and C) from a manifest. A single-process venue started as above does not collide with it, provided the ports differ.
