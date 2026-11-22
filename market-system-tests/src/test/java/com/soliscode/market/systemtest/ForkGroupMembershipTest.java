/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0158 — guards the fork-group partition: every `*SystemTest`/`*SmokeTest`
/// class in this package must appear in exactly one `ForkGroup*Suite`, or it
/// would silently never run (surefire's includes pattern only selects the
/// suites).
@Tag("system")
class ForkGroupMembershipTest {

    private static final List<Class<?>> SUITES = List.of(
            ForkGroup1Suite.class, ForkGroup2Suite.class,
            ForkGroup3Suite.class, ForkGroup4Suite.class, ForkGroup5KafkaSuite.class);

    @Test
    void everySystemTestClassIsInExactlyOneForkGroup() throws IOException {
        Map<String, Integer> memberCounts = new HashMap<>();
        for (final Class<?> suite : SUITES) {
            SelectClasses sel = suite.getAnnotation(SelectClasses.class);
            assertThat(sel).as("suite %s has @SelectClasses", suite).isNotNull();
            for (final Class<?> member : sel.value()) {
                memberCounts.merge(member.getSimpleName(), 1, Integer::sum);
            }
        }

        List<String> missing = new ArrayList<>();
        Path dir = Path.of("src/test/java/com/soliscode/market/systemtest");
        try (Stream<Path> files = Files.list(dir)) {
            files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith("SystemTest.java") || n.endsWith("SmokeTest.java"))
                    .map(n -> n.substring(0, n.length() - 5))
                    .forEach(name -> {
                        if (!memberCounts.containsKey(name)) {
                            missing.add(name);
                        }
                    });
        }
        assertThat(missing)
                .as("classes not in any ForkGroup*Suite (they would never run)")
                .isEmpty();

        List<String> duplicated = memberCounts.entrySet().stream()
                .filter(e -> e.getValue() > 1).map(Map.Entry::getKey).toList();
        assertThat(duplicated)
                .as("classes in more than one ForkGroup*Suite (they would run twice)")
                .isEmpty();
    }
}
