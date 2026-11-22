/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.soak;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;

/// T-0272 — one run of a soak test: which venue it tests, how long it runs, and where its evidence
/// goes.
///
/// **The venue.** A soak test runs a released venue, as a caller does: the `market-app` boot jar of
/// release `market.soak.version` from the local Maven repository (`market.soak.repository`, which
/// the build sets to Maven's). `market.soak.jar` names a jar directly instead, to try an unreleased
/// change; such a run is reported as `unreleased` and counts for no release.
///
/// **The length.** `market.soak.length` is `short` (about 20 minutes, for checking a change) or
/// `full` (what a release is judged on). Each test gives its own minutes for each;
/// `market.soak.minutes` overrides them.
///
/// **The evidence.** `target/soak/<time>-<test>/` holds what the test writes, and:
///
/// - `run.properties`: the test, the release, the jar, the length, the minutes, the JVM, the machine
///   and the start;
/// - `load.csv`: the machine's load average every minute, so that a result can be read against what
///   else was running;
/// - `result.properties`, written at the end: `verdict=pass` or `verdict=fail`, the reason of a
///   failure, and the test's own measurements. `scripts/release/soak-suite.sh` reads it.
///
/// Thread safety: one run per test, on its thread; the load sampler is its own daemon thread.
final class SoakRun implements AutoCloseable {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final String test;
    private final Path dir;
    private final Path jar;
    private final String version;
    private final String length;
    private final int minutes;
    private final long startNanos = System.nanoTime();
    private final ScheduledExecutorService loadSampler;
    private final Map<String, String> measurements = new LinkedHashMap<>();

    private SoakRun(final String testArg, final Path dirArg, final Path jarArg, final String versionArg,
            final String lengthArg, final int minutesArg) {
        this.test = testArg;
        this.dir = dirArg;
        this.jar = jarArg;
        this.version = versionArg;
        this.length = lengthArg;
        this.minutes = minutesArg;
        this.loadSampler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "soak-load-sampler");
            thread.setDaemon(true);
            return thread;
        });
    }

    /// Starts a run: resolves the venue, creates the evidence directory and starts sampling the load.
    ///
    /// @param test the soak test's class
    /// @param shortMinutes its length at `short`
    /// @param fullMinutes its length at `full`
    /// @return the run
    static SoakRun start(final Class<?> test, final int shortMinutes, final int fullMinutes) {
        String length = System.getProperty("market.soak.length", "short").trim();
        int minutes = switch (length) {
            case "short" -> shortMinutes;
            case "full" -> fullMinutes;
            default -> throw new IllegalArgumentException(
                    "market.soak.length is short or full, not '" + length + "'");
        };
        minutes = Integer.getInteger("market.soak.minutes", minutes);
        String explicit = blankToNull(System.getProperty("market.soak.jar"));
        String version;
        Path jar;
        if (explicit != null) {
            version = "unreleased";
            jar = Path.of(explicit).toAbsolutePath();
        } else {
            version = blankToNull(System.getProperty("market.soak.version"));
            if (version == null) {
                throw new IllegalStateException("Give the release to soak: -Dmarket.soak.version=0.1.N "
                        + "(or -Dmarket.soak.jar=<path> for an unreleased jar)");
            }
            jar = releasedJar(version);
        }
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("No venue jar at " + jar
                    + (explicit == null ? " (is release " + version + " installed in the local repository?)" : ""));
        }
        String name = test.getSimpleName();
        Path dir = Path.of("target", "soak", STAMP.format(LocalDateTime.now()) + "-" + name).toAbsolutePath();
        SoakRun run = new SoakRun(name, dir, jar, version, length, minutes);
        run.begin();
        return run;
    }

    /// The boot jar of a release in the local Maven repository.
    ///
    /// @param version the release
    /// @return its path
    static Path releasedJar(final String version) {
        String repository = blankToNull(System.getProperty("market.soak.repository"));
        Path root = repository != null ? Path.of(repository)
                : Path.of(System.getProperty("user.home"), ".m2", "repository");
        return root.resolve(Path.of("com", "soliscode", "market-app", version, "market-app-" + version + "-boot.jar"));
    }

    /// The evidence directory.
    ///
    /// @return the directory
    Path dir() {
        return dir;
    }

    /// The venue jar this run tests.
    ///
    /// @return the jar
    Path jar() {
        return jar;
    }

    /// How long the load runs.
    ///
    /// @return the minutes
    int minutes() {
        return minutes;
    }

    /// Records a measurement for `result.properties`.
    ///
    /// @param key its name
    /// @param value its value
    void measure(final String key, final Object value) {
        measurements.put(key, String.valueOf(value));
    }

    /// Ends the run as passed: writes `result.properties`.
    void pass() {
        result("pass", null);
    }

    /// Ends the run as failed: writes `result.properties` with the reason.
    ///
    /// @param reason why
    void fail(final Throwable reason) {
        String message = String.valueOf(reason.getMessage()).replaceAll("\\s+", " ").trim();
        result("fail", reason.getClass().getSimpleName() + ": " + message);
    }

    @Override
    public void close() {
        loadSampler.shutdownNow();
    }

    private void begin() {
        try {
            Files.createDirectories(dir);
            Map<String, String> props = new LinkedHashMap<>();
            props.put("test", test);
            props.put("version", version);
            props.put("jar", jar.toString());
            props.put("length", length);
            props.put("minutes", Integer.toString(minutes));
            props.put("java", System.getProperty("java.version"));
            props.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                    + System.getProperty("os.arch"));
            props.put("cpus", Integer.toString(Runtime.getRuntime().availableProcessors()));
            props.put("start", Instant.now().toString());
            write(dir.resolve("run.properties"), props);
            Files.writeString(dir.resolve("load.csv"), "seconds,load1\n");
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        loadSampler.scheduleAtFixedRate(this::sampleLoad, 0, 60, TimeUnit.SECONDS);
    }

    private void sampleLoad() {
        double load = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos);
        try {
            Files.writeString(dir.resolve("load.csv"), String.format("%d,%.2f%n", seconds, load),
                    StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (final IOException e) {
            // A lost sample: the run goes on.
        }
    }

    private void result(final String verdict, final @Nullable String reason) {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("test", test);
        props.put("version", version);
        props.put("length", length);
        props.put("minutes", Integer.toString(minutes));
        props.put("verdict", verdict);
        if (reason != null) {
            props.put("reason", reason);
        }
        props.put("end", Instant.now().toString());
        props.putAll(measurements);
        try {
            write(dir.resolve("result.properties"), props);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(final Path file, final Map<String, String> props) throws IOException {
        StringBuilder out = new StringBuilder();
        props.forEach((k, v) -> out.append(k).append('=').append(v.replace("\n", " ")).append('\n'));
        Files.writeString(file, out.toString());
    }

    private static @Nullable String blankToNull(final @Nullable String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
