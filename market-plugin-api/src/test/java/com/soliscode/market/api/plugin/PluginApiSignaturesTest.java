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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.plugin.fixture.ExposedElsewhere;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0413 (ADR 051 §2): the plugin API keeps its compatibility rule. `src/test/resources/plugin-api`
/// holds the public signatures of every released version; a released list is never edited.
///
/// To change the API: set the version by the rule (ADR 051 §2) in `PluginApiVersion.CURRENT`, the
/// module's POM and the root POM's `market-plugin-api.version`, run this test, and copy
/// `target/plugin-api-<version>.signatures`, which it writes, into the lists.
@Tag("unit")
class PluginApiSignaturesTest {

    private static List<String> current = List.of();
    private static List<Version> released = List.of();

    @BeforeAll
    static void readSignatures() throws IOException, URISyntaxException {
        Path classes = Path.of(PluginApiVersion.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        current = PluginApiSignatures.of(PluginApiVersion.class.getClassLoader(),
                PluginApiSignatures.classNames(classes));
        Path lists = Path.of(Objects.requireNonNull(
                PluginApiSignaturesTest.class.getResource("/plugin-api/" + PluginApiVersion.BASELINE + ".signatures"),
                "the 1.0.0 list").toURI()).getParent();
        List<Version> versions = new ArrayList<>();
        try (Stream<Path> files = Files.list(lists)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".signatures")).toList()) {
                String name = file.getFileName().toString();
                versions.add(new Version(name.substring(0, name.length() - ".signatures".length()),
                        Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList()));
            }
        }
        versions.sort(Comparator.comparing(Version::number));
        released = versions;
        Path written = classes.getParent().resolve("plugin-api-" + PluginApiVersion.CURRENT + ".signatures");
        Files.write(written, current, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("the newest list is the current version's, and has exactly the current signatures")
    void theNewestListIsTheCurrentVersionsAndHasExactlyTheCurrentSignatures() {
        Version newest = released.getLast();
        assertThat(newest.name()).as("the newest list's version").isEqualTo(PluginApiVersion.CURRENT);
        assertThat(current).as("the current signatures against %s.signatures (the current ones are in"
                + " target/plugin-api-%s.signatures)", newest.name(), PluginApiVersion.CURRENT)
                .containsExactlyElementsOf(newest.lines());
    }

    @Test
    @DisplayName("every list of the current major version is still in the current signatures")
    void everyListOfTheCurrentMajorVersionIsStillInTheCurrentSignatures() {
        for (final Version version : sameMajor()) {
            assertThat(current).as("signatures of %s removed or changed (a major version)", version.name())
                    .containsAll(version.lines());
        }
    }

    @Test
    @DisplayName("within the major version no type gains an enum constant, a record component or an abstract method")
    void withinTheMajorVersionNoTypeGainsAnEnumConstantARecordComponentOrAnAbstractMethod() {
        for (final Version version : sameMajor()) {
            Set<String> types = new HashSet<>();
            // Interfaces and abstract classes: a plugin implements or extends them, so a new abstract
            // method breaks it.
            Set<String> abstracts = new HashSet<>();
            for (final String line : version.lines()) {
                if (line.startsWith("type ")) {
                    String[] words = line.split(" ");
                    String name = typeName(words);
                    types.add(name);
                    if (List.of(words).contains("interface") || List.of(words).contains("abstract")) {
                        abstracts.add(name);
                    }
                }
            }
            List<String> added = new ArrayList<>();
            for (final String line : current) {
                if (version.lines().contains(line)) {
                    continue;
                }
                boolean breaking = (line.startsWith(PluginApiSignatures.ENUM_CONSTANT)
                        || line.startsWith(PluginApiSignatures.RECORD_COMPONENT))
                        && types.contains(owner(line, line.startsWith(PluginApiSignatures.ENUM_CONSTANT) ? '.' : '#'));
                boolean abstractMethod = line.startsWith("method ") && line.contains(" abstract")
                        && abstracts.contains(owner(line, '#'));
                if (breaking || abstractMethod) {
                    added.add(line);
                }
            }
            assertThat(added).as("added since %s: each needs a major version", version.name()).isEmpty();
        }
    }

    @Test
    @DisplayName("a patch version changes no signature")
    void aPatchVersionChangesNoSignature() {
        String minor = majorMinor(PluginApiVersion.CURRENT);
        for (final Version version : released) {
            if (majorMinor(version.name()).equals(minor)) {
                assertThat(current).as("the signatures of %s (same major and minor)", version.name())
                        .containsExactlyElementsOf(version.lines());
            }
        }
    }

    @Test
    @DisplayName("a type change and a removed method are seen as breaking")
    void aTypeChangeAndARemovedMethodAreSeenAsBreaking() {
        List<String> lines = PluginApiSignatures.of(getClass().getClassLoader(),
                List.of(PluginApiVersion.class.getName()));
        assertThat(lines).contains("type public final class com.soliscode.market.api.plugin.PluginApiVersion",
                "field com.soliscode.market.api.plugin.PluginApiVersion.BASELINE:java.lang.String"
                        + " public static final =1.0.0",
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
        assertThat(without.containsAll(lines)).as("removing it is seen by check 3").isFalse();
    }

    @Test
    @DisplayName("a protected enum nested in another package is read with its ordinals")
    void aProtectedEnumNestedInAnotherPackageIsReadWithItsOrdinals() {
        String mode = ExposedElsewhere.class.getName() + "$Mode";
        List<String> lines = PluginApiSignatures.of(getClass().getClassLoader(),
                List.of(ExposedElsewhere.class.getName(), mode));
        assertThat(lines).contains("enum-constant " + mode + ".FIRST #0", "enum-constant " + mode + ".SECOND #1");
    }

    private static List<Version> sameMajor() {
        String major = PluginApiVersion.CURRENT.substring(0, PluginApiVersion.CURRENT.indexOf('.'));
        return released.stream().filter(v -> v.name().startsWith(major + ".")).toList();
    }

    private static String majorMinor(final String version) {
        return version.substring(0, version.lastIndexOf('.'));
    }

    /// The type a member line belongs to: the name before its separator (`#` for a method or
    /// record component, `.` before an enum constant's name).
    private static String owner(final String line, final char separator) {
        String element = line.substring(line.indexOf(' ') + 1);
        element = element.substring(0, element.indexOf(' ') < 0 ? element.length() : element.indexOf(' '));
        int end = separator == '#' ? element.indexOf('#') : element.lastIndexOf('.');
        return element.substring(0, end);
    }

    /// The name in a type line: the word after its kind.
    private static String typeName(final String[] words) {
        for (int i = 0; i < words.length - 1; i++) {
            if (List.of("interface", "enum", "record", "class", "annotation").contains(words[i])) {
                String name = words[i + 1];
                int generic = name.indexOf('<');
                return generic < 0 ? name : name.substring(0, generic);
            }
        }
        throw new IllegalStateException("no type name in " + String.join(" ", words));
    }

    /// One released version's list.
    private record Version(String name, List<String> lines) {

        /// The version as one number that sorts as major, minor, patch do.
        long number() {
            String[] p = name.split("\\.");
            return (Long.parseLong(p[0]) << 40) | (Long.parseLong(p[1]) << 20) | Long.parseLong(p[2]);
        }
    }
}
