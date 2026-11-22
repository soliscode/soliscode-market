/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/// T-0263: finds a module's Spring Boot jar in its build directory, whatever the project's
/// version (`0.1-SNAPSHOT` for an ordinary build, `0.1.N` for a release build).
public final class BootJars {

    private BootJars() {
    }

    /// The `<module>-<version>-boot.jar` in `targetDirectory`. Where there is none, or several, the
    /// path of the snapshot build's jar, which a caller's existence check then reports as missing.
    ///
    /// @param targetDirectory the module's build directory
    /// @param module the module's artifact id
    /// @return the jar's absolute, normalised path
    public static Path in(final Path targetDirectory, final String module) {
        Path directory = targetDirectory.toAbsolutePath().normalize();
        Path found = null;
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> jars = Files.newDirectoryStream(directory, module + "-*-boot.jar")) {
                for (final Path jar : jars) {
                    if (found != null) {
                        found = null;
                        break;
                    }
                    found = jar;
                }
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to list " + directory, e);
            }
        }
        return found != null ? found : directory.resolve(module + "-0.1-SNAPSHOT-boot.jar");
    }
}
