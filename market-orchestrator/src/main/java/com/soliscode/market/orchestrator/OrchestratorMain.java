/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator;

import java.io.PrintWriter;
import java.util.Arrays;
import java.util.OptionalInt;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import com.soliscode.market.orchestrator.agent.OrchestratorAgentApplication;
import com.soliscode.market.orchestrator.cli.OrchestratorCli;
import com.soliscode.market.orchestrator.coordinator.OrchestratorCoordinatorApplication;

import picocli.CommandLine;

/// Single Main-Class entry for the orchestrator fat jar.
///
/// Dispatches on the first argument:
///
/// - `coordinator [args...]` — boots [OrchestratorCoordinatorApplication]
/// - `agent       [args...]` — boots [OrchestratorAgentApplication]
/// - `cli         [args...]` — invokes [OrchestratorCli]
///
/// This lets the same fat jar serve all three roles. The system-test
/// harness uses this dispatcher to spawn coordinator + agent JVMs from
/// one jar produced by `spring-boot:repackage`.
public final class OrchestratorMain {

    private OrchestratorMain() { }

    /// Fat-jar entry point. First arg selects the role; rest is forwarded.
    ///
    /// @param args role + role-specific args
    public static void main(final String[] args) {
        OptionalInt exitCode = dispatch(args, OrchestratorCoordinatorApplication::main,
            OrchestratorAgentApplication::main, rest -> new CommandLine(new OrchestratorCli()).execute(rest),
            OrchestratorMain::usageError);
        if (exitCode.isPresent()) {
            System.exit(exitCode.getAsInt());
        }
    }

    /// Runs the role the first argument names with the rest of the arguments.
    ///
    /// @param args role + role-specific args
    /// @param coordinator boots the coordinator
    /// @param agent boots the agent
    /// @param cli runs the CLI and returns its exit code
    /// @param err where a usage error is written
    /// @return the code the JVM exits with, or empty for a role that keeps running (coordinator, agent)
    static OptionalInt dispatch(final String[] args, final Consumer<String[]> coordinator,
            final Consumer<String[]> agent, final ToIntFunction<String[]> cli, final Supplier<PrintWriter> err) {
        if (args.length == 0) {
            return usage(err.get());
        }
        String role = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        switch (role) {
            case "coordinator" -> coordinator.accept(rest);
            case "agent"       -> agent.accept(rest);
            case "cli"         -> {
                return OptionalInt.of(cli.applyAsInt(rest));
            }
            default -> {
                PrintWriter out = err.get();
                out.println("Unknown role: " + role);
                return usage(out);
            }
        }
        return OptionalInt.empty();
    }

    private static OptionalInt usage(final PrintWriter err) {
        err.println("Usage: java -jar market-orchestrator.jar <coordinator|agent|cli> [args...]");
        return OptionalInt.of(2);
    }

    // The operator's console, through picocli's error writer (standard error, flushed on each line),
    // as the CLI role writes its own errors.
    private static PrintWriter usageError() {
        return new CommandLine(new OrchestratorCli()).getErr();
    }
}
