/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;

/// Test helper: a copy of a record with one component replaced, so a test can vary one field of
/// the wide update and request records without spelling out every other.
final class RecordWith {

    private RecordWith() {
    }

    /// Returns a copy of `base` with the component named `component` set to `value`.
    ///
    /// @param base      the record to copy
    /// @param component the component's name
    /// @param value     its new value
    /// @param <R>       the record type
    /// @return the copy, made through the canonical constructor
    @SuppressWarnings("unchecked")
    static <R extends Record> R with(final R base, final String component, final Object value) {
        RecordComponent[] components = base.getClass().getRecordComponents();
        Object[] args = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        boolean found = false;
        try {
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                boolean match = components[i].getName().equals(component);
                found |= match;
                args[i] = match ? value : components[i].getAccessor().invoke(base);
            }
            if (!found) {
                throw new IllegalArgumentException("no component " + component + " in " + base.getClass());
            }
            Constructor<?> canonical = base.getClass().getDeclaredConstructor(types);
            return (R) canonical.newInstance(args);
        } catch (final InvocationTargetException e) {
            throw new IllegalStateException(e.getCause());
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
