package com.soliscode.market.orchestrator;

import java.io.PrintWriter;
import java.util.Arrays;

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
        if (args.length == 0) {
            usageAndExit();
        }
        String role = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        switch (role) {
            case "coordinator" -> OrchestratorCoordinatorApplication.main(rest);
            case "agent"       -> OrchestratorAgentApplication.main(rest);
            case "cli"         -> System.exit(
                new CommandLine(new OrchestratorCli()).execute(rest));
            default -> {
                usageError().println("Unknown role: " + role);
                usageAndExit();
            }
        }
    }

    private static void usageAndExit() {
        usageError().println(
            "Usage: java -jar market-orchestrator.jar <coordinator|agent|cli> [args...]");
        System.exit(2);
    }

    // The operator's console, through picocli's error writer (standard error, flushed on each line),
    // as the CLI role writes its own errors.
    private static PrintWriter usageError() {
        return new CommandLine(new OrchestratorCli()).getErr();
    }
}
