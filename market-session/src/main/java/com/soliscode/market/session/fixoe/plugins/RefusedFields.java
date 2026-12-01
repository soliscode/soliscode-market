/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

/// The fields a dialect refuses on one message, with their names, from a resource file. Each of its
/// lines has a tag, a name, and a character for each message the field is refused on.
///
/// Thread safety: filled when it is created and not changed.
public final class RefusedFields {

    private final Int2ObjectHashMap<String> names = new Int2ObjectHashMap<>();

    /// Reads a message's refused fields.
    ///
    /// @param resource the resource file
    /// @param message the message's character in it
    public RefusedFields(final String resource, final char message) {
        try (InputStream in = Objects.requireNonNull(RefusedFields.class.getResourceAsStream(resource), resource)) {
            for (final String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().toList()) {
                if (line.startsWith("#")) {
                    continue;
                }
                String[] words = line.split(" ", -1);
                if (words[2].indexOf(message) >= 0) {
                    names.put(Integer.parseInt(words[0]), words[1]);
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read " + resource, e);
        }
    }

    /// Returns a refused field's name.
    ///
    /// @param tag the field's tag
    /// @return its name, or `null` when it is not refused on this message
    public @Nullable String name(final int tag) {
        return names.get(tag);
    }
}
