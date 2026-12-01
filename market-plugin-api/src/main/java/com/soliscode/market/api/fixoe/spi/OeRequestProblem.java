/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/// The one thing about a request that its dialect finds wrong. The dialect says what is wrong; the
/// platform decides the answer and its text (F-040 Rule OEP-5).
///
/// A view has at most one, so a dialect makes one only for a request that will be refused.
///
/// @param kind      what is wrong
/// @param fieldName the field's FIX name, e.g. `OrderRestrictions`
/// @param tag       the field's tag
/// @param value     the value as sent, where the problem is its value; else `null`
public record OeRequestProblem(Kind kind, String fieldName, int tag, @Nullable String value) {

    /// What is wrong with a request.
    public enum Kind {
        /// The venue does not support the field, whatever its value.
        UNSUPPORTED_FIELD,

        /// The venue does not support the field's value.
        UNSUPPORTED_VALUE,

        /// A required field is missing or empty.
        MISSING_FIELD,

        /// The field's value is not one the field can have.
        INVALID_VALUE,

        /// A field that may come once comes more than once, whatever its values. A dialect finds this
        /// before any other problem, since it cannot say which value the client meant.
        REPEATED_FIELD
    }

    /// Checks that the problem names its kind and field.
    public OeRequestProblem {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(fieldName, "fieldName");
    }
}
