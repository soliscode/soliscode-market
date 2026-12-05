/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.plugin.fixture.ExposedElsewhere;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0413, T-0585 (ADR 051 §2): an API change cannot be released without a new `0.1.n`.
/// `src/test/resources/plugin-api` holds one list, the public signatures of the current version,
/// named for it. The anchor is the last venue release (its tag, read with git): while the version is
/// that release's, the signatures must be that release's; otherwise the version is that release's
/// `n` plus one, so `n` goes up at most once between releases ([ReleasedPluginApi]; `release.sh`
/// runs this test before it tags a release).
///
/// To change the API: if the version is still the last release's, raise `n` by one in
/// `PluginApiVersion.CURRENT`, the module's POM and the root POM's `market-plugin-api.version`; run
/// this test, and replace the list with `target/plugin-api-<version>.signatures`, which it writes. A
/// change of meaning alone also raises `n`, and the list is renamed for it.
@Tag("unit")
class PluginApiSignaturesTest {

    private static final String SUFFIX = ".signatures";

    private static List<String> current = List.of();
    private static List<String> lists = List.of();
    private static Path directory = Path.of("");

    @BeforeAll
    static void readSignatures() throws IOException, URISyntaxException {
        Path classes = Path.of(PluginApiVersion.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        current = PluginApiSignatures.of(PluginApiVersion.class.getClassLoader(),
                PluginApiSignatures.classNames(classes));
        // The source folder, not target/test-classes: resource copying never deletes a removed list.
        directory = Path.of("src/test/resources/plugin-api").toAbsolutePath();
        try (Stream<Path> files = Files.list(directory)) {
            lists = files.map(f -> f.getFileName().toString()).sorted().toList();
        }
        Path written = classes.getParent().resolve("plugin-api-" + PluginApiVersion.CURRENT + SUFFIX);
        Files.write(written, current, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("the only list is the current version's")
    void theOnlyListIsTheCurrentVersions() {
        assertThat(lists).as("the lists in src/test/resources/plugin-api: before 1.0 only the current version's")
                .containsExactly(PluginApiVersion.CURRENT + SUFFIX);
    }

    @Test
    @DisplayName("the current signatures are exactly the current version's list, so a change needs a new 0.1.n")
    void theCurrentSignaturesAreExactlyTheCurrentVersionsList() throws IOException {
        List<String> listed = Files.readAllLines(directory.resolve(PluginApiVersion.CURRENT + SUFFIX),
                StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        assertThat(current).as("the current signatures against %s%s: an API change raises n (the current ones"
                + " are in target/plugin-api-%s%s)", PluginApiVersion.CURRENT, SUFFIX, PluginApiVersion.CURRENT,
                SUFFIX).containsExactlyElementsOf(listed);
    }

    @Test
    @DisplayName("the version is the last release's with its signatures, or that release's n plus one")
    void theVersionIsTheLastReleasesWithItsSignaturesOrThatReleasesNPlusOne() throws IOException {
        new ReleasedPluginApi(Path.of("").toAbsolutePath()).verify(PluginApiVersion.CURRENT, current);
    }

    @Test
    @DisplayName("a type change and a removed method are seen as breaking")
    void aTypeChangeAndARemovedMethodAreSeenAsBreaking() {
        List<String> lines = PluginApiSignatures.of(getClass().getClassLoader(),
                List.of(PluginApiVersion.class.getName()));
        assertThat(lines).contains("type public final class com.soliscode.market.api.plugin.PluginApiVersion",
                "field com.soliscode.market.api.plugin.PluginApiVersion.CURRENT:java.lang.String public static final");
        assertThat(current).anyMatch(l -> l.startsWith(PluginApiSignatures.ENUM_CONSTANT))
                .anyMatch(l -> l.startsWith(PluginApiSignatures.RECORD_COMPONENT))
                .anyMatch(l -> l.startsWith("method ") && l.endsWith(" default"))
                .anyMatch(l -> l.contains("java.util.Map<java.lang.String, java.lang.String>"));
    }

    @Test
    @DisplayName("a protected member type is in the lists, a package private one is not")
    void aProtectedMemberTypeIsInTheListsAPackagePrivateOneIsNot() {
        String exposed = ExposedForSignatures.class.getName();
        String forSubclasses = ExposedForSignatures.ForSubclasses.class.getName();
        String hidden = ExposedForSignatures.Hidden.class.getName();
        List<String> lines = PluginApiSignatures.of(getClass().getClassLoader(),
                List.of(exposed, forSubclasses, hidden));
        assertThat(lines).anyMatch(l -> l.startsWith("type ") && l.endsWith(forSubclasses))
                .anyMatch(l -> l.startsWith("method " + forSubclasses + "#value"))
                .noneMatch(l -> l.contains(hidden))
                .contains("field " + exposed + ".LIMIT:int protected static final =3")
                .contains("method " + exposed + "#open():void public throws java.io.IOException");
        List<String> without = lines.stream().filter(l -> !l.contains("ForSubclasses")).toList();
        assertThat(without.containsAll(lines)).as("removing it is seen by the check").isFalse();
    }

    @Test
    @DisplayName("a protected enum nested in another package is read with its ordinals")
    void aProtectedEnumNestedInAnotherPackageIsReadWithItsOrdinals() {
        String mode = ExposedElsewhere.class.getName() + "$Mode";
        List<String> lines = PluginApiSignatures.of(getClass().getClassLoader(),
                List.of(ExposedElsewhere.class.getName(), mode));
        assertThat(lines).contains("enum-constant " + mode + ".FIRST #0", "enum-constant " + mode + ".SECOND #1");
    }
}
