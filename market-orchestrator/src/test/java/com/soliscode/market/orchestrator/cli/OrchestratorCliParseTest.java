package com.soliscode.market.orchestrator.cli;

import org.junit.jupiter.api.Test;

import picocli.CommandLine;
import picocli.CommandLine.ParseResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Verifies the [OrchestratorCli] subcommand surface parses correctly.
///
/// Uses picocli's `parseArgs` rather than `execute` — we want to assert
/// what the CLI *would* call rather than actually round-trip HTTP to
/// the coordinator (which would need a fixture). The HTTP layer is
/// exercised by the REST controller's own tests.
class OrchestratorCliParseTest {

    private CommandLine parser() {
        return new CommandLine(new OrchestratorCli());
    }

    @Test
    void apply_parses_manifest_path_and_operator() {
        ParseResult pr = parser().parseArgs(
            "apply", "/tmp/manifest.json", "--operator", "alice");
        assertThat(pr.subcommand()).isNotNull();
        OrchestratorCli.ApplyCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.manifestPath.toString()).isEqualTo("/tmp/manifest.json");
        assertThat(cmd.operator).isEqualTo("alice");
    }

    @Test
    void deploy_advance_parses_deployId() {
        ParseResult pr = parser().parseArgs("deploy", "advance", "deploy-abc-123");
        ParseResult deploy = pr.subcommand();
        assertThat(deploy.commandSpec().name()).isEqualTo("deploy");
        ParseResult advance = deploy.subcommand();
        assertThat(advance.commandSpec().name()).isEqualTo("advance");
        OrchestratorCli.DeployAdvanceCommand cmd =
            advance.commandSpec().commandLine().getCommand();
        assertThat(cmd.deployId).isEqualTo("deploy-abc-123");
    }

    @Test
    void deploy_abort_parses_deployId() {
        ParseResult pr = parser().parseArgs("deploy", "abort", "d-99");
        OrchestratorCli.DeployAbortCommand cmd =
            pr.subcommand().subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.deployId).isEqualTo("d-99");
    }

    @Test
    void failover_parses_int_shard_id() {
        ParseResult pr = parser().parseArgs("failover", "7");
        OrchestratorCli.FailoverCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.shardId).isEqualTo(7);
    }

    @Test
    void migrate_parses_all_required_options() {
        ParseResult pr = parser().parseArgs(
            "migrate", "42",
            "--from", "1",
            "--to", "5",
            "--reason", "LOAD_BALANCING",
            "--operator", "scheduler");
        OrchestratorCli.MigrateCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.instrumentId).isEqualTo(42);
        assertThat(cmd.sourceShardId).isEqualTo(1);
        assertThat(cmd.targetShardId).isEqualTo(5);
        assertThat(cmd.reason).isEqualTo("LOAD_BALANCING");
        assertThat(cmd.operator).isEqualTo("scheduler");
    }

    @Test
    void migrate_defaults_reason_to_operator() {
        ParseResult pr = parser().parseArgs(
            "migrate", "42", "--from", "1", "--to", "5", "--operator", "alice");
        OrchestratorCli.MigrateCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.reason).isEqualTo("OPERATOR");
    }

    @Test
    void migrate_missing_required_option_throws() {
        assertThatThrownBy(() -> parser().parseArgs(
                "migrate", "42", "--to", "5", "--operator", "alice"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }

    @Test
    void migration_status_parses_instrument_id() {
        ParseResult pr = parser().parseArgs("migration-status", "42");
        OrchestratorCli.MigrationStatusCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.instrumentId).isEqualTo(42);
    }

    @Test
    void cancel_migration_parses_instrument_id() {
        ParseResult pr = parser().parseArgs("cancel-migration", "42");
        OrchestratorCli.CancelMigrationCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.instrumentId).isEqualTo(42);
    }

    @Test
    void global_coordinator_url_option_recognised() {
        ParseResult pr = parser().parseArgs(
            "--coordinator", "http://prod-coord:9000", "status");
        OrchestratorCli root = pr.commandSpec().commandLine().getCommand();
        assertThat(root.coordinatorUrl).isEqualTo("http://prod-coord:9000");
    }

    @Test
    void global_token_option_recognised() {
        ParseResult pr = parser().parseArgs(
            "--token", "secret-bearer", "status");
        OrchestratorCli root = pr.commandSpec().commandLine().getCommand();
        assertThat(root.token).isEqualTo("secret-bearer");
    }

    @Test
    void session_bind_parses_required_options() {
        ParseResult pr = parser().parseArgs(
            "session-bind",
            "--region", "us-east-prod",
            "--host", "host-2",
            "--operator", "alice");
        OrchestratorCli.SessionBindCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.region).isEqualTo("us-east-prod");
        assertThat(cmd.hostId).isEqualTo("host-2");
        assertThat(cmd.operator).isEqualTo("alice");
    }

    @Test
    void session_bind_missing_required_throws() {
        assertThatThrownBy(() -> parser().parseArgs(
                "session-bind", "--region", "us-east-prod", "--host", "host-2"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }

    @Test
    void session_binding_parses_region() {
        ParseResult pr = parser().parseArgs("session-binding", "us-east-prod");
        OrchestratorCli.SessionBindingCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.region).isEqualTo("us-east-prod");
    }

    @Test
    void drain_parses_required_options() {
        ParseResult pr = parser().parseArgs(
            "drain", "--host", "host-2", "--operator", "alice");
        OrchestratorCli.DrainCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.hostId).isEqualTo("host-2");
        assertThat(cmd.operator).isEqualTo("alice");
    }

    @Test
    void drain_missing_required_option_throws() {
        assertThatThrownBy(() -> parser().parseArgs(
                "drain", "--host", "host-2"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }
}
