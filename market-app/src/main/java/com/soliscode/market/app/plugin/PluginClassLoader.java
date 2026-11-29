/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// The class loader the venue discovers its plugins through (T-0413, ADR 051 §3): the venue's own,
/// or, with `market.plugins.directory` set, one class loader over every jar in that directory
/// whose parent is the venue's.
///
/// The parent is asked first, so a jar in the directory cannot replace a venue class. A held
/// directory loader is closed by [#close()], after the plugins' registries have stopped (they
/// depend on this bean).
///
/// Thread safety: built and closed on the start-up and shutdown thread; [#loader()] may be read
/// from any thread.
public final class PluginClassLoader implements Closeable {

    /// The setting that names the directory.
    static final String SETTING = "market.plugins.directory";

    private static final Logger LOG = LoggerFactory.getLogger(PluginClassLoader.class);
    /// A jar holding an SBE market-data plugin declares it here; SBE plugins are not part of the
    /// plugin API and are not discovered in the directory (ADR 051 §3, #415).
    private static final String SBE_SERVICE =
            "META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin";

    private final ClassLoader loader;
    private final @Nullable URLClassLoader directoryLoader;
    private final List<Path> jars;

    private PluginClassLoader(final ClassLoader loaderArg, final @Nullable URLClassLoader directoryLoaderArg,
            final List<Path> jarsArg) {
        this.loader = loaderArg;
        this.directoryLoader = directoryLoaderArg;
        this.jars = List.copyOf(jarsArg);
    }

    /// Opens the plugin class loader.
    ///
    /// @param directory the plugin directory, or `null` for the class path only
    /// @param parent the venue's class loader
    /// @return the plugin class loader
    /// @throws IllegalStateException if the directory does not exist, is not a readable directory,
    ///         or holds a jar that cannot be opened or whose manifest has a `Class-Path` (start-up
    ///         fails)
    public static PluginClassLoader open(final @Nullable Path directory, final ClassLoader parent) {
        if (directory == null) {
            return new PluginClassLoader(parent, null, List.of());
        }
        if (!Files.isDirectory(directory) || !Files.isReadable(directory)) {
            throw new IllegalStateException(SETTING + " = '" + directory
                    + "' is not a readable directory; start-up refused");
        }
        List<Path> jars = jarsIn(directory);
        List<URL> urls = new ArrayList<>();
        for (final Path jar : jars) {
            check(jar);
            urls.add(url(jar));
            LOG.info("Plugin directory {}: jar {}", directory, jar.getFileName());
        }
        if (jars.isEmpty()) {
            LOG.info("Plugin directory {} holds no jar", directory);
        }
        URLClassLoader directoryLoader = new URLClassLoader("market-plugins", urls.toArray(new URL[0]), parent);
        return new PluginClassLoader(directoryLoader, directoryLoader, jars);
    }

    /// Returns the class loader to discover plugins through.
    ///
    /// @return the directory's class loader, or the venue's when no directory is set
    public ClassLoader loader() {
        return loader;
    }

    /// Returns the jars of the plugin directory, in the order they are on the class loader.
    ///
    /// @return the jars; empty when no directory is set
    public List<Path> jars() {
        return jars;
    }

    /// Whether a class was loaded from the plugin directory.
    ///
    /// @param type the class
    /// @return `true` if the directory's class loader defined it
    public boolean fromDirectory(final Class<?> type) {
        return directoryLoader != null && directoryLoader.equals(type.getClassLoader());
    }

    /// Closes the directory's class loader, if one is held.
    ///
    /// @throws IOException if closing a jar fails
    @Override
    public void close() throws IOException {
        if (directoryLoader != null) {
            directoryLoader.close();
        }
    }

    private static List<Path> jarsIn(final Path directory) {
        try (Stream<Path> entries = Files.list(directory)) {
            List<Path> jars = entries.filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(p -> !Files.isDirectory(p))
                    .sorted((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()))
                    .toList();
            for (final Path jar : jars) {
                // A broken link, or anything else that is not a file, would be skipped without a word.
                if (!Files.isRegularFile(jar)) {
                    throw new IllegalStateException(SETTING + ": " + jar
                            + " is not a readable file (a broken link?); start-up refused");
                }
            }
            return jars;
        } catch (final IOException e) {
            throw new UncheckedIOException(SETTING + ": cannot list " + directory, e);
        }
    }

    /// Opens a jar as the class loader would, so that one it would skip without a word refuses
    /// start-up instead, and refuses a manifest `Class-Path`, which the class loader would follow
    /// out of the directory.
    private static void check(final Path jar) {
        try (JarFile file = new JarFile(jar.toFile())) {
            Manifest manifest = file.getManifest();
            if (manifest != null && manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH) != null) {
                throw new IllegalStateException(SETTING + ": the manifest of " + jar
                        + " has a Class-Path, which would load jars from outside the directory; start-up refused");
            }
            if (file.getEntry(SBE_SERVICE) != null) {
                LOG.warn("Plugin directory: {} declares an SBE market-data plugin, which is not discovered"
                        + " from the directory (only the FIX plugin interfaces are in the plugin API)", jar);
            }
        } catch (final IOException e) {
            throw new IllegalStateException(SETTING + ": " + jar + " cannot be opened as a jar; start-up refused", e);
        }
    }

    private static URL url(final Path jar) {
        try {
            return jar.toUri().toURL();
        } catch (final MalformedURLException e) {
            throw new IllegalStateException(SETTING + ": " + jar, e);
        }
    }
}
