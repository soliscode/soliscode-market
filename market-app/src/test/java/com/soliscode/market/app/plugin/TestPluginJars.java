/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.jspecify.annotations.Nullable;

/// Writes plugin jars for the tests (T-0413). A jar may hold only a service file naming classes on
/// the test class path: the class loader finds the provider class through its parent, and only a
/// test that puts the jar in a plugin directory discovers it.
final class TestPluginJars {

    private TestPluginJars() {
    }

    /// Writes a jar holding one service file.
    ///
    /// @param jar the jar to write
    /// @param service the plugin interface
    /// @param providers the provider class names, one per line
    /// @return the jar
    /// @throws IOException if writing fails
    static Path serviceJar(final Path jar, final Class<?> service, final String... providers) throws IOException {
        return jar(jar, null, Map.of("META-INF/services/" + service.getName(), String.join("\n", providers) + "\n"));
    }

    /// Writes a jar.
    ///
    /// @param jar the jar to write
    /// @param classPath the manifest's `Class-Path`, or `null` for none
    /// @param entries entry names and their text
    /// @return the jar
    /// @throws IOException if writing fails
    static Path jar(final Path jar, final @Nullable String classPath, final Map<String, String> entries)
            throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (classPath != null) {
            manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
        }
        try (OutputStream file = Files.newOutputStream(jar);
                JarOutputStream out = new JarOutputStream(file, manifest)) {
            for (final Map.Entry<String, String> entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }
}
