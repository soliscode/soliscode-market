/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.soak;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0272 — soak tests live in this module and nowhere else, so that no build runs one by
/// accident and every soak run finds them all. It runs in every build (it is quick).
///
/// - A Java source outside this module named `*Soak*`, or in a `soak` package, fails it: a soak
///   test belongs here.
/// - An integration test here (`*IT`) not named `*SoakIT` fails it: the name marks a soak test, so
///   that a soak run is known by its classes (Failsafe runs every `*IT` here since parent 0.1.19).
class SoakMembershipTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();
    private static final Path ROOT = MODULE.getParent();

    @Test
    @DisplayName("soak tests live only in this module")
    void soakTestsLiveOnlyInThisModule() throws IOException {
        List<String> outside = new ArrayList<>();
        try (Stream<Path> modules = Files.list(ROOT)) {
            for (final Path module : modules.filter(Files::isDirectory).toList()) {
                if (module.equals(MODULE) || !Files.isDirectory(module.resolve("src"))) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(module.resolve("src"))) {
                    files.filter(p -> p.toString().endsWith(".java"))
                            .filter(p -> p.getFileName().toString().contains("Soak")
                                    || p.toString().contains("/soak/"))
                            .map(p -> ROOT.relativize(p).toString())
                            .forEach(outside::add);
                }
            }
        }
        assertThat(outside).as("soak tests outside market-soak-tests (move them here)").isEmpty();
    }

    @Test
    @DisplayName("every integration test here is a soak test")
    void everyIntegrationTestHereIsASoakTest() throws IOException {
        List<String> unselected = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MODULE.resolve(Path.of("src", "test", "java")))) {
            files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith("IT.java") && !n.endsWith("SoakIT.java"))
                    .forEach(unselected::add);
        }
        assertThat(unselected).as("integration tests not named *SoakIT (a soak test is named *SoakIT)").isEmpty();
    }

    @Test
    void theModuleHasItsSoakTests() throws IOException {
        try (Stream<Path> files = Files.walk(MODULE.resolve(Path.of("src", "test", "java")))) {
            assertThat(files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith("SoakIT.java")))
                    .as("the scan looks where the soak tests are").contains("HeapSoakIT.java");
        }
    }
}
