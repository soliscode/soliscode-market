/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The plugin API as the last venue release left it (T-0585, ADR 051 §2), read from git, and the
/// rule that anchors the current version to it. The last release is the newest tag `v0.1.N` by
/// number, as `release.sh` finds it. A tag is not part of a change, so a change cannot rewrite the
/// anchor.
final class ReleasedPluginApi {

    /// The form of a version before the API's 1.0.
    static final String NUMBERED = "0\\.1\\.(0|[1-9]\\d*)";

    private static final String MODULE = "market-plugin-api/";
    private static final String VERSION_FILE = MODULE
            + "src/main/java/com/soliscode/market/api/plugin/PluginApiVersion.java";
    private static final Pattern CURRENT = Pattern.compile("String CURRENT = \"([^\"]*)\";");
    private static final Pattern RELEASE_TAG = Pattern.compile("v0\\.1\\.(0|[1-9]\\d*)");
    private static final long TIMEOUT_SECONDS = 30;

    private final Path directory;

    /// Reads the git repository a directory is in.
    ///
    /// @param workTree a directory inside the git work tree
    ReleasedPluginApi(final Path workTree) {
        this.directory = workTree;
    }

    /// Checks a version and its signatures against the last release: while the version is the
    /// release's, the signatures must be the release's list; otherwise the version must be the
    /// release's `n` plus one, or 0.1.0 after a release that declared no `0.1.n`.
    ///
    /// @param version the current version
    /// @param signatures the current signatures
    /// @throws AssertionError if the version breaks the rule
    /// @throws IOException if git cannot be run, finds no release tag, or a release cannot be read
    void verify(final String version, final List<String> signatures) throws IOException {
        String tag = tag();
        Optional<String> released = version(tag);
        if (released.isEmpty()) {
            if (!"0.1.0".equals(version)) {
                throw new AssertionError(tag + " declared no 0.1.n, so the plugin API is 0.1.0, not " + version);
            }
            return;
        }
        String last = released.get();
        List<String> listed = signatures(tag, last).orElseThrow(() -> new IOException(
                tag + " declares plugin API " + last + " but has no list of it"));
        if (version.equals(last)) {
            if (!signatures.equals(listed)) {
                throw new AssertionError("the plugin API's signatures differ from those of " + last + ", which "
                        + tag + " released: an API change raises n to 0.1." + (number(last) + 1));
            }
        } else if (!version.equals("0.1." + (number(last) + 1))) {
            throw new AssertionError(tag + " released plugin API " + last + ", so the version is " + last
                    + " or 0.1." + (number(last) + 1) + ", not " + version + " (n goes up by one at most between"
                    + " releases)");
        }
    }

    /// The last release's tag: the newest `v0.1.N` by number.
    ///
    /// @return the tag
    /// @throws IOException if git cannot be run or there is no release tag
    String tag() throws IOException {
        String tags = git("tag", "-l", "v0.1.*").orElseThrow(() -> new IOException("git tag failed in " + directory));
        return tags.lines().map(String::strip).filter(t -> RELEASE_TAG.matcher(t).matches())
                .max(Comparator.comparingLong(t -> Long.parseLong(t.substring("v0.1.".length()))))
                .orElseThrow(() -> new IOException("no release tag v0.1.N in " + directory));
    }

    /// The plugin API version a release declared.
    ///
    /// @param tag the release's tag
    /// @return its `PluginApiVersion.CURRENT` when that is a `0.1.n`, or empty if the release had no
    ///         plugin API or declared a version before T-0585's numbering
    /// @throws IOException if git cannot be run or read the tag, or the release has the version file
    ///         but it cannot be read or has no `CURRENT` this can read (none of which may pass for
    ///         "none")
    Optional<String> version(final String tag) throws IOException {
        // --full-tree: ls-tree reads paths from the current directory, which is the module's.
        String listed = git("ls-tree", "--full-tree", "--name-only", tag, "--", VERSION_FILE)
                .orElseThrow(() -> new IOException("git cannot read the tree of " + tag));
        if (listed.isBlank()) {
            return Optional.empty();
        }
        String source = git("show", tag + ":" + VERSION_FILE)
                .orElseThrow(() -> new IOException(tag + " has " + VERSION_FILE + " but git cannot read it"));
        Matcher matcher = CURRENT.matcher(source);
        if (!matcher.find()) {
            throw new IOException(tag + " has " + VERSION_FILE + " but no CURRENT that can be read");
        }
        String version = matcher.group(1);
        return version.matches(NUMBERED) ? Optional.of(version) : Optional.empty();
    }

    /// A release's signature list for a version.
    ///
    /// @param tag the release's tag
    /// @param version the version it declared
    /// @return the list's non-blank lines, or empty if the release has no list of that version
    /// @throws IOException if git cannot be run
    Optional<List<String>> signatures(final String tag, final String version) throws IOException {
        return git("show", tag + ":" + MODULE + "src/test/resources/plugin-api/" + version + ".signatures")
                .map(text -> text.lines().filter(l -> !l.isBlank()).toList());
    }

    private static int number(final String version) {
        return Integer.parseInt(version.substring(version.lastIndexOf('.') + 1));
    }

    /// Runs git in the directory.
    ///
    /// @return its standard output, or empty if it exits with a status other than 0
    private Optional<String> git(final String... arguments) throws IOException {
        ProcessBuilder builder = new ProcessBuilder();
        builder.command().add("git");
        builder.command().add("-C");
        builder.command().add(directory.toString());
        builder.command().addAll(List.of(arguments));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        // A GIT_DIR or GIT_WORK_TREE inherited from a hook would point git at another repository.
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        Process process = builder.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            in.transferTo(out);
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("git " + String.join(" ", arguments) + " did not finish");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted running git", e);
        }
        return process.exitValue() == 0 ? Optional.of(out.toString(StandardCharsets.UTF_8)) : Optional.empty();
    }
}
