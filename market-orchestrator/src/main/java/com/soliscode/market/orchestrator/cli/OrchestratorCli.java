/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.cli;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Callable;

import org.jspecify.annotations.Nullable;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/// Operator-facing CLI for the venue orchestrator.
///
/// Subcommands:
///
/// | Command | Purpose |
/// |---|---|
/// | `apply <manifest>` | Submit a new deployment manifest |
/// | `status` | Show coordinator status summary |
/// | `deploy advance <deployId>` | Manually advance a rolling deploy |
/// | `deploy abort <deployId>` | Abort an in-flight deploy |
/// | `failover <shardId>` | Trigger a primary→standby handoff for a shard |
/// | `migrate <instrumentId> --to <shardId>` | Move an instrument's book to a different shard |
/// | `migration-status <instrumentId>` | Show migration progress |
/// | `cancel-migration <instrumentId>` | Cancel an in-flight migration |
///
/// Auth + endpoint discovery via global options or environment:
///
///   - `--coordinator <url>` or `MARKET_ORCHESTRATOR_URL` (default
///     `http://localhost:8080`)
///   - `--token <token>` or `MARKET_ORCHESTRATOR_TOKEN`
///
/// Exit codes: 0 on success, 1 on operator error (bad args, conflict),
/// 2 on orchestrator-internal failure (5xx response).
@Command(name = "orchestrator",
    description = "Venue orchestrator operator CLI",
    mixinStandardHelpOptions = true,
    subcommands = {
        OrchestratorCli.ApplyCommand.class,
        OrchestratorCli.StatusCommand.class,
        OrchestratorCli.DeployCommand.class,
        OrchestratorCli.FailoverCommand.class,
        OrchestratorCli.MigrateCommand.class,
        OrchestratorCli.MigrationStatusCommand.class,
        OrchestratorCli.CancelMigrationCommand.class,
        OrchestratorCli.SessionBindCommand.class,
        OrchestratorCli.MarketDataBindCommand.class,
        OrchestratorCli.MarketDataSlotsCommand.class,
        OrchestratorCli.SessionBindingCommand.class,
        OrchestratorCli.DrainCommand.class
    })
public final class OrchestratorCli implements Runnable {

    @Option(names = "--coordinator",
        description = "Coordinator base URL (default: $MARKET_ORCHESTRATOR_URL or http://localhost:8080)")
    @Nullable String coordinatorUrl;

    @Option(names = "--token",
        description = "Bearer token (default: $MARKET_ORCHESTRATOR_TOKEN)")
    @Nullable String token;

    @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;

    /// Creates the top-level CLI command.
    public OrchestratorCli() {
    }

    @Override
    public void run() {
        // No-args invocation prints help via picocli's built-in
        usage(injected(spec));
    }

    CoordinatorHttpClient client(final CommandLine.Model.CommandSpec command) {
        OrchestratorCli root = (OrchestratorCli) command.root().userObject();
        String url = root.coordinatorUrl != null
            ? root.coordinatorUrl
            : envOr("MARKET_ORCHESTRATOR_URL", "http://localhost:8080");
        String tok = root.token != null
            ? root.token
            : envOr("MARKET_ORCHESTRATOR_TOKEN", "");
        return new CoordinatorHttpClient(url, tok);
    }

    private static String envOr(final String key, final String fallback) {
        String v = System.getenv(key);
        return v == null ? fallback : v;
    }

    static int exitFor(final HttpResponse<String> resp) {
        int sc = resp.statusCode();
        if (sc / 100 == 2) {
            return 0;
        }
        if (sc / 100 == 4) {
            return 1;
        }
        return 2;
    }

    // Output goes to picocli's writers (standard output and error unless a caller sets others), so
    // that the operator sees it and a test can capture it.
    static void printResponse(final CommandLine.Model.CommandSpec command, final HttpResponse<String> resp) {
        PrintWriter out = command.commandLine().getOut();
        out.println("HTTP " + resp.statusCode());
        out.println(resp.body());
    }

    static void usage(final CommandLine.Model.CommandSpec command) {
        CommandLine cli = command.commandLine();
        cli.usage(cli.getOut());
    }

    // ---------------- Subcommands ----------------

    @Command(name = "apply", description = "Submit a deployment manifest")
    static final class ApplyCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Path to manifest JSON")
        Path manifestPath = Path.of("");
        @Option(names = "--operator", required = true, description = "Operator identity")
        String operator = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() throws IOException {
            String manifestJson = Files.readString(manifestPath);
            String body = "{\"manifest\":" + manifestJson + ",\"operator\":\""
                + escape(operator) + "\"}";
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/manifests/apply", body);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "status", description = "Show coordinator status summary")
    static final class StatusCommand implements Callable<Integer> {
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .get("/coordinator/v1/status");
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "deploy", description = "Deploy lifecycle commands",
        subcommands = {DeployAdvanceCommand.class, DeployAbortCommand.class,
                       DeployStatusCommand.class})
    static final class DeployCommand implements Runnable {
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override public void run() {
            usage(injected(spec));
        }
    }

    @Command(name = "advance", description = "Advance a rolling deploy one step")
    static final class DeployAdvanceCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Deploy id")
        String deployId = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/deploys/" + deployId + "/advance", null);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "abort", description = "Abort an in-flight rolling deploy")
    static final class DeployAbortCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Deploy id")
        String deployId = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/deploys/" + deployId + "/abort", null);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "status", description = "Show deploy status")
    static final class DeployStatusCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Deploy id")
        String deployId = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .get("/coordinator/v1/deploys/" + deployId + "/status");
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "failover", description = "Trigger a primary→standby failover")
    static final class FailoverCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Shard id")
        int shardId;
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/failover/" + shardId, null);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "migrate", description = "Migrate an instrument to another shard")
    static final class MigrateCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Instrument id")
        int instrumentId;
        @Option(names = "--from", required = true, description = "Source shard id")
        int sourceShardId;
        @Option(names = "--to", required = true, description = "Target shard id")
        int targetShardId;
        @Option(names = "--reason", defaultValue = "OPERATOR",
            description = "Reason: FAILOVER | LOAD_BALANCING | ACTIVATION | EVICTION | OPERATOR")
        String reason = "";
        @Option(names = "--operator", required = true, description = "Operator identity")
        String operator = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            String body = "{\"instrumentId\":" + instrumentId
                + ",\"sourceShardId\":" + sourceShardId
                + ",\"targetShardId\":" + targetShardId
                + ",\"reason\":\"" + escape(reason) + "\""
                + ",\"operator\":\"" + escape(operator) + "\"}";
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/migrations", body);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "migration-status", description = "Show instrument migration status")
    static final class MigrationStatusCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Instrument id")
        int instrumentId;
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .get("/coordinator/v1/migrations/" + instrumentId);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "cancel-migration", description = "Cancel an in-flight migration")
    static final class CancelMigrationCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Instrument id")
        int instrumentId;
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/migrations/" + instrumentId + "/cancel", null);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "session-bind",
        description = "Bind the session-active role to a host (Topology D cold-spare promotion)")
    static final class SessionBindCommand implements Callable<Integer> {
        @Option(names = "--region", required = true, description = "Region identifier")
        String region = "";
        @Option(names = "--host", required = true, description = "Host id of the new active session")
        String hostId = "";
        @Option(names = "--operator", required = true, description = "Operator identity")
        String operator = "";
        @Option(names = "--gateway", defaultValue = "1", description = "Gateway (T-0522), default 1")
        int gateway = 1;
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            String body = "{\"region\":\"" + escape(region) + "\""
                + ",\"activeHostId\":\"" + escape(hostId) + "\""
                + ",\"operator\":\"" + escape(operator) + "\""
                + ",\"gateway\":" + gateway + "}";
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/session/bind", body);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "session-binding", description = "Show current session binding for a region")
    static final class SessionBindingCommand implements Callable<Integer> {
        @Parameters(index = "0", description = "Region")
        String region = "";
        @Option(names = "--gateway", defaultValue = "1", description = "Gateway (T-0522), default 1")
        int gateway = 1;
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .get("/coordinator/v1/session/" + region + "/binding?gateway=" + gateway);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "md-bind",
        description = "Bind a slot of the market-data layer to a market-data process (T-0266)")
    static final class MarketDataBindCommand implements Callable<Integer> {
        @Option(names = "--slot", required = true, description = "The slot")
        int slot;
        @Option(names = "--process", required = true, description = "The market-data process's number")
        int process;
        @Option(names = "--operator", required = true, description = "Operator identity")
        String operator = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            String body = "{\"slot\":" + slot + ",\"process\":" + process
                + ",\"operator\":\"" + escape(operator) + "\"}";
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/market-data/bind", body);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "md-slots", description = "Show the market-data layer's slots and their holders (T-0266)")
    static final class MarketDataSlotsCommand implements Callable<Integer> {
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .get("/coordinator/v1/market-data/slots");
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    @Command(name = "drain", description = "Drain a host — stop all supervised processes for planned maintenance")
    static final class DrainCommand implements Callable<Integer> {
        @Option(names = "--host", required = true, description = "Host id to drain")
        String hostId = "";
        @Option(names = "--operator", required = true, description = "Operator identity")
        String operator = "";
        @CommandLine.Spec CommandLine.Model.@Nullable CommandSpec spec;
        @Override
        public Integer call() {
            String body = "{\"operator\":\"" + escape(operator) + "\"}";
            HttpResponse<String> resp = root(injected(spec)).client(injected(spec))
                .post("/coordinator/v1/hosts/" + hostId + "/drain", body);
            printResponse(injected(spec), resp);
            return exitFor(resp);
        }
    }

    // picocli injects every @Spec field before it runs a command.
    private static CommandLine.Model.CommandSpec injected(final CommandLine.Model.@Nullable CommandSpec command) {
        return Objects.requireNonNull(command, "picocli injects the command spec");
    }

    private static OrchestratorCli root(final CommandLine.Model.CommandSpec command) {
        return (OrchestratorCli) command.root().userObject();
    }

    private static String escape(final String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
