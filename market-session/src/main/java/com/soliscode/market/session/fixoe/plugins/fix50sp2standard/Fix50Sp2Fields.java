/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

/// The fields the dialect refuses, by message, with their names (Feature 040 §6.2, "Unsupported
/// instructions", "Pegged orders" and "Mass cancels"). They are in a resource file, because a
/// mass cancel's are some 2,560: every field of the instrument and the underlying.
///
/// Thread safety: each set is filled when the class is initialised and not changed.
final class Fix50Sp2Fields {

    /// Refused on a `NewOrderSingle (35=D)`.
    static final Fix50Sp2Fields NEW_ORDER = new Fix50Sp2Fields('D');
    /// Refused on an `OrderCancelReplaceRequest (35=G)`.
    static final Fix50Sp2Fields REPLACE = new Fix50Sp2Fields('G');
    /// Refused on every `OrderMassCancelRequest (35=q)`.
    static final Fix50Sp2Fields MASS_CANCEL = new Fix50Sp2Fields('q');
    /// Refused on an `OrderMassCancelRequest (35=q)` of type 7 alone.
    static final Fix50Sp2Fields MASS_CANCEL_ALL = new Fix50Sp2Fields('7');

    private static final String RESOURCE = "/fixoe/fix50sp2-refused-fields.txt";

    private final Int2ObjectHashMap<String> names = new Int2ObjectHashMap<>();

    private Fix50Sp2Fields(final char message) {
        try (InputStream in = Objects.requireNonNull(Fix50Sp2Fields.class.getResourceAsStream(RESOURCE),
                RESOURCE)) {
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
            throw new UncheckedIOException("cannot read " + RESOURCE, e);
        }
    }

    /// Returns a refused field's name.
    ///
    /// @param tag the field's tag
    /// @return its name, or `null` when it is not refused on this message
    @Nullable String name(final int tag) {
        return names.get(tag);
    }
}
