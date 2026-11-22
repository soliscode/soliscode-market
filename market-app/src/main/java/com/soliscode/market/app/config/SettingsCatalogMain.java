/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Path;

/// T-0277 — The build's entry point to [SettingsCatalogGenerator]: writes the venue's settings
/// catalog and its Markdown page (`market-app`'s `process-classes` phase).
public final class SettingsCatalogMain {

    private SettingsCatalogMain() {
    }

    /// Writes the catalog and its Markdown page.
    ///
    /// @param args the catalog file to write, the Markdown file to write, and the venue's version
    /// @throws IOException if a file cannot be read or written
    public static void main(final String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("usage: SettingsCatalogMain <json out> <markdown out> <version>");
        }
        SettingsCatalogGenerator.write(Path.of(args[0]), Path.of(args[1]), args[2]);
    }
}
