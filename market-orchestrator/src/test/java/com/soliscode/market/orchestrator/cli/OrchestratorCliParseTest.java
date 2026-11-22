/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.cli;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("apply parses manifest path and operator")
    void applyParsesManifestPathAndOperator() {
        ParseResult pr = parser().parseArgs(
            "apply", "/tmp/manifest.json", "--operator", "alice");
        assertThat(pr.subcommand()).isNotNull();
        OrchestratorCli.ApplyCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.manifestPath.toString()).isEqualTo("/tmp/manifest.json");
        assertThat(cmd.operator).isEqualTo("alice");
    }

    @Test
    @DisplayName("deploy advance parses deploy id")
    void deployAdvanceParsesDeployId() {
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
    @DisplayName("deploy abort parses deploy id")
    void deployAbortParsesDeployId() {
        ParseResult pr = parser().parseArgs("deploy", "abort", "d-99");
        OrchestratorCli.DeployAbortCommand cmd =
            pr.subcommand().subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.deployId).isEqualTo("d-99");
    }

    @Test
    @DisplayName("failover parses int shard id")
    void failoverParsesIntShardId() {
        ParseResult pr = parser().parseArgs("failover", "7");
        OrchestratorCli.FailoverCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.shardId).isEqualTo(7);
    }

    @Test
    @DisplayName("migrate parses all required options")
    void migrateParsesAllRequiredOptions() {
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
    @DisplayName("migrate defaults reason to operator")
    void migrateDefaultsReasonToOperator() {
        ParseResult pr = parser().parseArgs(
            "migrate", "42", "--from", "1", "--to", "5", "--operator", "alice");
        OrchestratorCli.MigrateCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.reason).isEqualTo("OPERATOR");
    }

    @Test
    @DisplayName("migrate missing required option throws")
    void migrateMissingRequiredOptionThrows() {
        assertThatThrownBy(() -> parser().parseArgs(
                "migrate", "42", "--to", "5", "--operator", "alice"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }

    @Test
    @DisplayName("migration status parses instrument id")
    void migrationStatusParsesInstrumentId() {
        ParseResult pr = parser().parseArgs("migration-status", "42");
        OrchestratorCli.MigrationStatusCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.instrumentId).isEqualTo(42);
    }

    @Test
    @DisplayName("cancel migration parses instrument id")
    void cancelMigrationParsesInstrumentId() {
        ParseResult pr = parser().parseArgs("cancel-migration", "42");
        OrchestratorCli.CancelMigrationCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.instrumentId).isEqualTo(42);
    }

    @Test
    @DisplayName("global coordinator url option recognised")
    void globalCoordinatorUrlOptionRecognised() {
        ParseResult pr = parser().parseArgs(
            "--coordinator", "http://prod-coord:9000", "status");
        OrchestratorCli root = pr.commandSpec().commandLine().getCommand();
        assertThat(root.coordinatorUrl).isEqualTo("http://prod-coord:9000");
    }

    @Test
    @DisplayName("global token option recognised")
    void globalTokenOptionRecognised() {
        ParseResult pr = parser().parseArgs(
            "--token", "secret-bearer", "status");
        OrchestratorCli root = pr.commandSpec().commandLine().getCommand();
        assertThat(root.token).isEqualTo("secret-bearer");
    }

    @Test
    @DisplayName("session bind parses required options")
    void sessionBindParsesRequiredOptions() {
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
    @DisplayName("session bind missing required throws")
    void sessionBindMissingRequiredThrows() {
        assertThatThrownBy(() -> parser().parseArgs(
                "session-bind", "--region", "us-east-prod", "--host", "host-2"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }

    @Test
    @DisplayName("session binding parses region")
    void sessionBindingParsesRegion() {
        ParseResult pr = parser().parseArgs("session-binding", "us-east-prod");
        OrchestratorCli.SessionBindingCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.region).isEqualTo("us-east-prod");
    }

    @Test
    @DisplayName("drain parses required options")
    void drainParsesRequiredOptions() {
        ParseResult pr = parser().parseArgs(
            "drain", "--host", "host-2", "--operator", "alice");
        OrchestratorCli.DrainCommand cmd =
            pr.subcommand().commandSpec().commandLine().getCommand();
        assertThat(cmd.hostId).isEqualTo("host-2");
        assertThat(cmd.operator).isEqualTo("alice");
    }

    @Test
    @DisplayName("drain missing required option throws")
    void drainMissingRequiredOptionThrows() {
        assertThatThrownBy(() -> parser().parseArgs(
                "drain", "--host", "host-2"))
            .isInstanceOf(CommandLine.MissingParameterException.class);
    }
}
