/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/// T-0413 (ADR 051): order-entry plugins built outside the venue's modules, loaded from
/// `market.plugins.directory` and used for a session's reports.
///
/// - `external-plugin/external-oe-plugin.jar` is committed, built by its `build.sh` against
///   `market-api` 0.1.35 alone, which is plugin API 1.0.0. It has no `pluginApiVersion()`, so this
///   venue's plugin API 2.0.0 refuses start-up and says to rebuild it (T-0182).
/// - `external-plugin/src-current` is compiled here, with only the `market-plugin-api` jar on the
///   class path (the installed one, or in a reactor build one packed from the module's classes):
///   the published artifact alone is enough to build a plugin, which declares
///   [PluginApiVersion#CURRENT].
///
/// Each plugin delegates to the standard FIX 4.4 dialect and sets `Text (58)` on every execution
/// report it encodes. The venue names the plugin in `market.oe-fix.default-dialect`, so every session
/// uses it; `OeDialectNegotiationSystemTest` maps one session to a plugin instead (T-0181).
@Tag("system")
class ExternalPluginSystemTest {

    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final int TAG_TEXT = 58;
    private static final Duration LOGON_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    Path dir;

    @Test
    @DisplayName("a plugin built against plugin API 1.0.0 refuses start up and is told to be rebuilt")
    void aPluginBuiltAgainstPluginApi100RefusesStartUpAndIsToldToBeRebuilt() throws Exception {
        Path plugins = Files.createDirectory(dir.resolve("plugins"));
        Path jar = Files.copy(resource("external-plugin/external-oe-plugin.jar"),
                plugins.resolve("external-oe-plugin.jar"));
        String plugin = "com.example.externaloe.ExternalOePlugin";
        try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader())) {
            assertThat(Arrays.stream(loader.loadClass(plugin).getDeclaredMethods()).map(m -> m.getName()))
                    .as("the committed plugin was built against 1.0.0, before pluginApiVersion() existed")
                    .doesNotContain("pluginApiVersion");
        }
        Throwable refusal = catchThrowable(() -> startVenue(SharedPortAllocator.allocate(), plugins,
                "external.fix.4.4.oe", "EXTOLD").close());
        assertThat(refusal).as("start-up is refused").isNotNull();
        Throwable cause = refusal;
        while (cause != null && !(cause.getCause() instanceof AbstractMethodError)) {
            cause = cause.getCause();
        }
        assertThat(cause).as("the refusal, whose cause is the method the plugin lacks: %s", refusal)
                .isInstanceOf(IllegalStateException.class);
        // between the two is the JVM's own text
        assertThat(Objects.requireNonNull(cause).getMessage())
                .startsWith("Start-up refused. Plugin " + plugin + " (" + jar.toUri().toURL()
                        + ") does not work with plugin API " + PluginApiVersion.CURRENT
                        + ": java.lang.AbstractMethodError: ")
                .endsWith(". Rebuild it for API " + PluginApiVersion.CURRENT + ".");
    }

    @Test
    @DisplayName("a plugin compiled against the published artifact alone loads and declares the current version")
    void aPluginCompiledAgainstThePublishedArtifactAloneLoadsAndDeclaresTheCurrentVersion() throws Exception {
        Path api = Path.of(PluginApiVersion.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(api)) {
            // A reactor build gives the module's classes, not its jar: they are the artifact's contents.
            api = jarOf(api, dir.resolve("market-plugin-api.jar"));
        }
        Path plugins = Files.createDirectory(dir.resolve("plugins"));
        compile(resource("external-plugin/src-current"), api, plugins.resolve("current-oe-plugin.jar"));
        assertPluginUsed(plugins, "external.current.fix.4.4.oe", "EXTNEW", PluginApiVersion.CURRENT,
                "external plugin 2.0");
    }

    /// Starts a venue with the plugin directory and the plugin as the default dialect, logs on, sends
    /// an order and checks its report's `Text`.
    private void assertPluginUsed(final Path plugins, final String formatId, final String client,
            final String declared, final String text) throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port, plugins, formatId, client);
        try {
            assertThat(venue.getBean(OeFixPluginRegistry.class).pluginByFormatId(formatId).pluginApiVersion())
                    .as("the version %s declares", formatId).isEqualTo(declared);
            venue.getBean(MarketStateManager.class).open();
            ResumingOrderEntryClient session = new ResumingOrderEntryClient(client, ACCEPTOR_COMP_ID);
            try {
                assertThat(session.connect("localhost", port, true, LOGON_TIMEOUT)).as("logon").isTrue();
                String clOrdId = "X-" + UUID.randomUUID().toString().substring(0, 8);
                session.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("1").build());
                ResumingOrderEntryClient.Report ack = session.awaitReport(clOrdId, '0', ANSWER_TIMEOUT);
                assertThat(ack).as("the order's acknowledgement").isNotNull();
                assertThat(Objects.requireNonNull(ack).view().getString(TAG_TEXT))
                        .as("Text (58), set by the plugin").isEqualTo(text);
            } finally {
                session.logout();
            }
        } finally {
            venue.close();
        }
    }

    /// Compiles a plugin's sources with only the plugin API jar on the class path, and packs them with
    /// their service file.
    private void compile(final Path sources, final Path api, final Path jar) throws IOException {
        JavaCompiler javac = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(), "the JDK's compiler");
        Path classes = Files.createDirectory(dir.resolve("classes"));
        List<String> args = new ArrayList<>(List.of("--release", "25", "-proc:none", "-classpath", api.toString(),
                "-d", classes.toString()));
        try (Stream<Path> files = Files.walk(sources)) {
            files.filter(f -> f.toString().endsWith(".java")).forEach(f -> args.add(f.toString()));
        }
        assertThat(javac.run(null, null, null, args.toArray(new String[0]))).as("javac's exit code").isZero();
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            add(out, classes, classes);
            add(out, sources.resolve("META-INF"), sources);
        }
    }

    /// Packs a classes directory into a jar.
    private static Path jarOf(final Path classes, final Path jar) throws IOException {
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            add(out, classes, classes);
        }
        return jar;
    }

    private static void add(final JarOutputStream out, final Path from, final Path root) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (final Path file : files.filter(Files::isRegularFile).filter(f -> !f.toString().endsWith(".java"))
                    .toList()) {
                out.putNextEntry(new JarEntry(root.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
    }

    private static Path resource(final String name) throws URISyntaxException {
        return Path.of(Objects.requireNonNull(ExternalPluginSystemTest.class.getClassLoader().getResource(name),
                name).toURI());
    }

    private ConfigurableApplicationContext startVenue(final int port, final Path plugins, final String formatId,
            final String client) throws IOException {
        Path work = Files.createDirectory(dir.resolve("venue"));
        List<String> args = List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + work.resolve("commands"),
                "--market.persistence.event-log-path=" + work.resolve("events"),
                "--market.persistence.snapshot-path=" + work.resolve("snapshots"),
                "--market.persistence.enabled=true",
                "--market.plugins.directory=" + plugins,
                "--market.oe-fix.default-dialect=" + formatId,
                "--market.firms[0].name=Plugin firm", "--market.firms[0].id=1",
                "--market.firms[0].smp-enabled=false",
                "--market.firms[0].sessions[0].target-comp-id=" + client,
                "--market.firms[0].sessions[0].heartbeat-interval=30",
                "--market.firms[0].sessions[0].cancel-on-disconnect=false",
                "--market.firms[0].sessions[0].allowed-instruments=*");
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
