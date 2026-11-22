/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [OrchestratorMain]'s dispatch on the role named by the first argument.
@Tag("unit")
class OrchestratorMainTest {

    private static final String USAGE = "Usage: java -jar market-orchestrator.jar <coordinator|agent|cli> [args...]";

    private final List<String> calls = new ArrayList<>();
    private final StringWriter err = new StringWriter();

    @Test
    @DisplayName("the coordinator and the agent get the rest of the arguments and keep running")
    void coordinatorAndAgentKeepRunning() {
        assertThat(dispatch("coordinator", "--a=1", "--b")).isEmpty();
        assertThat(dispatch("agent", "--c")).isEmpty();
        assertThat(calls).containsExactly("coordinator [--a=1, --b]", "agent [--c]");
        assertThat(err.toString()).isEmpty();
    }

    @Test
    @DisplayName("the CLI's exit code is the JVM's")
    void cliExitCodeIsReturned() {
        assertThat(dispatch("cli", "status")).hasValue(7);
        assertThat(calls).containsExactly("cli [status]");
    }

    @Test
    @DisplayName("no role prints the usage and exits 2")
    void noRolePrintsUsage() {
        assertThat(dispatch()).hasValue(2);
        assertThat(err.toString()).isEqualTo(USAGE + System.lineSeparator());
        assertThat(calls).isEmpty();
    }

    @Test
    @DisplayName("an unknown role is named, then the usage printed, and exits 2")
    void unknownRolePrintsUsage() {
        assertThat(dispatch("broker", "x")).hasValue(2);
        assertThat(err.toString()).isEqualTo("Unknown role: broker" + System.lineSeparator()
            + USAGE + System.lineSeparator());
        assertThat(calls).isEmpty();
    }

    private OptionalInt dispatch(final String... args) {
        PrintWriter out = new PrintWriter(err, true);
        return OrchestratorMain.dispatch(args,
            rest -> calls.add("coordinator " + List.of(rest)),
            rest -> calls.add("agent " + List.of(rest)),
            rest -> {
                calls.add("cli " + List.of(rest));
                return 7;
            },
            () -> out);
    }
}
