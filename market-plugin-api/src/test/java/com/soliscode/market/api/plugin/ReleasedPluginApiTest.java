/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0585 (ADR 051 §2): the anchor of the plugin API's number to the last release, against a git
/// repository made for each test, with release tags as `release.sh` makes them. Each check runs from
/// the module's directory, as `PluginApiSignaturesTest` does under surefire, so a git command that
/// reads paths from the current directory would fail here.
@Tag("unit")
class ReleasedPluginApiTest {

    private static final String API = "market-plugin-api/";
    private static final String VERSION_FILE = API
            + "src/main/java/com/soliscode/market/api/plugin/PluginApiVersion.java";
    private static final List<String> RELEASED = List.of("method a.B#c():void public abstract");
    private static final List<String> CHANGED = List.of("method a.B#c():void public abstract",
            "method a.B#d():void public abstract");

    @TempDir
    Path repo;

    @Test
    @DisplayName("after a release of 0.1.4: the same version with its list and 0.1.5 pass")
    void theSameVersionWithItsListAndTheNextPass() throws Exception {
        release("v0.1.40", "0.1.4", RELEASED);
        ReleasedPluginApi api = api();
        assertThatCode(() -> api.verify("0.1.4", RELEASED)).doesNotThrowAnyException();
        assertThatCode(() -> api.verify("0.1.5", CHANGED)).doesNotThrowAnyException();
        assertThatCode(() -> api.verify("0.1.5", RELEASED)).as("a change of meaning alone").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("after a release of 0.1.4: the same version with other signatures fails")
    void theSameVersionWithOtherSignaturesFails() throws Exception {
        release("v0.1.40", "0.1.4", RELEASED);
        assertThatThrownBy(() -> api().verify("0.1.4", CHANGED))
                .isInstanceOf(AssertionError.class)
                .hasMessage("the plugin API's signatures differ from those of 0.1.4, which v0.1.40 released: an API"
                        + " change raises n to 0.1.5");
    }

    @Test
    @DisplayName("after a release of 0.1.4: a version that skips a number, goes back or is not 0.1.n fails")
    void aVersionThatSkipsGoesBackOrIsMalformedFails() throws Exception {
        release("v0.1.40", "0.1.4", RELEASED);
        for (final String version : List.of("0.1.6", "0.1.3", "1.0.0", "8.0.0")) {
            assertThatThrownBy(() -> api().verify(version, CHANGED))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("v0.1.40 released plugin API 0.1.4, so the version is 0.1.4 or 0.1.5, not "
                            + version);
        }
    }

    @Test
    @DisplayName("the newest release by number is the anchor, not the newest by name or by commit")
    void theNewestReleaseByNumberIsTheAnchor() throws Exception {
        release("v0.1.9", "0.1.2", RELEASED);
        release("v0.1.10", "0.1.3", RELEASED);
        git("tag", "v0.1.x");
        git("tag", "v0.1.09");
        assertThat(api().tag()).isEqualTo("v0.1.10");
    }

    @Test
    @DisplayName("after a release with no 0.1.n the version is 0.1.0")
    void afterAReleaseWithNoNumberedVersionItIs010() throws Exception {
        release("v0.1.35", null, List.of());
        ReleasedPluginApi api = api();
        assertThatCode(() -> api.verify("0.1.0", CHANGED)).doesNotThrowAnyException();
        assertThatThrownBy(() -> api.verify("0.1.1", CHANGED)).isInstanceOf(AssertionError.class)
                .hasMessage("v0.1.35 declared no 0.1.n, so the plugin API is 0.1.0, not 0.1.1");
        release("v0.1.36", "8.0.0", RELEASED);
        assertThatCode(() -> api.verify("0.1.0", CHANGED)).as("a release of 8.0.0, before the numbering")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a release whose version cannot be read, or that has no list of it, fails rather than passing")
    void aReleaseWhoseVersionCannotBeReadFails() throws Exception {
        write(VERSION_FILE, "class PluginApiVersion { static final String CURRENT = OTHER; }");
        commitAndTag("v0.1.50");
        assertThatThrownBy(() -> api().verify("0.1.0", CHANGED)).isInstanceOf(IOException.class)
                .hasMessageContaining("v0.1.50 has").hasMessageContaining("but no CURRENT that can be read");
        write(VERSION_FILE, "    public static final String CURRENT = \"0.1.7\";");
        commitAndTag("v0.1.51");
        assertThatThrownBy(() -> api().verify("0.1.7", CHANGED)).isInstanceOf(IOException.class)
                .hasMessage("v0.1.51 declares plugin API 0.1.7 but has no list of it");
        assertThatThrownBy(() -> api().verify("0.1.8", CHANGED)).isInstanceOf(IOException.class)
                .as("a version that moves on needs the release's list too")
                .hasMessage("v0.1.51 declares plugin API 0.1.7 but has no list of it");
    }

    @Test
    @DisplayName("a tag whose version file git cannot read fails rather than counting as a release with no 0.1.n")
    void aTagWhoseVersionFileCannotBeReadFails() throws Exception {
        release("v0.1.60", "0.1.0", RELEASED);
        Path blob = repo.resolve(".git/objects");
        String id = gitOut("rev-parse", "v0.1.60:" + VERSION_FILE).strip();
        Files.delete(blob.resolve(id.substring(0, 2)).resolve(id.substring(2)));
        assertThatThrownBy(() -> api().verify("0.1.0", CHANGED)).isInstanceOf(IOException.class)
                .hasMessageContaining("v0.1.60 has").hasMessageContaining("but git cannot read it");
    }

    @Test
    @DisplayName("no release tag, or no git repository, fails")
    void noReleaseTagOrNoRepositoryFails(@TempDir final Path elsewhere) throws Exception {
        git("init", "-q");
        assertThatThrownBy(() -> api().tag()).isInstanceOf(IOException.class)
                .hasMessageContaining("no release tag v0.1.N");
        assertThatThrownBy(() -> new ReleasedPluginApi(elsewhere).tag()).isInstanceOf(IOException.class)
                .hasMessageContaining("git tag failed");
    }

    /// The anchor as the real check makes it: from the module's directory inside the repository.
    private ReleasedPluginApi api() throws IOException {
        return new ReleasedPluginApi(Files.createDirectories(repo.resolve(API)));
    }

    /// Commits a release that declares a version (none if `null`) with its list, and tags it.
    private void release(final String tag, final @Nullable String version, final List<String> list) throws Exception {
        if (version != null) {
            write(VERSION_FILE, "public final class PluginApiVersion {\n    public static final String CURRENT = \""
                    + version + "\";\n}\n");
            write(API + "src/test/resources/plugin-api/" + version + ".signatures", String.join("\n", list) + "\n");
        } else {
            write("README", tag + "\n");
        }
        commitAndTag(tag);
    }

    private void write(final String path, final String text) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private void commitAndTag(final String tag) throws Exception {
        if (!Files.isDirectory(repo.resolve(".git"))) {
            git("init", "-q");
        }
        git("add", "-A");
        git("commit", "-q", "-m", tag);
        git("tag", "-a", tag, "-m", tag);
    }

    private void git(final String... arguments) throws Exception {
        gitOut(arguments);
    }

    private String gitOut(final String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString(), "-c", "user.name=test", "-c",
                "user.email=test@example.invalid", "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("git %s finished", List.of(arguments)).isTrue();
        assertThat(process.exitValue()).as("git %s: %s", List.of(arguments), out).isZero();
        return out;
    }
}
