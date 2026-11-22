/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.cli;

import picocli.CommandLine;

/// The operator CLI's entry point: picocli parses the arguments and runs the matching
/// [OrchestratorCli] subcommand. The orchestrator jar reaches it as `java -jar
/// market-orchestrator.jar cli ...` ([com.soliscode.market.orchestrator.OrchestratorMain]).
public final class OrchestratorCliMain {

    private OrchestratorCliMain() {
    }

    /// Runs the CLI and exits with its code: 0 on success, 1 on an operator error, 2 on an
    /// orchestrator-internal failure.
    ///
    /// @param args CLI args, parsed by picocli
    public static void main(final String[] args) {
        System.exit(new CommandLine(new OrchestratorCli()).execute(args));
    }
}
