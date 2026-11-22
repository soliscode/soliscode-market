/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.util.Collection;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// The steps by which the topology base classes start the clients and contexts they share between
/// test classes, and shut them down.
public final class SharedResources {

    private static final Logger LOG = LoggerFactory.getLogger(SharedResources.class);

    private SharedResources() {
    }

    /// The shared resource, started now if there is none yet.
    ///
    /// @param <T> its type
    /// @param current the resource held, if any
    /// @param start makes and starts one
    /// @return `current`, or the one `start` made
    public static <T> T orStart(final @Nullable T current, final Supplier<T> start) {
        return current != null ? current : start.get();
    }

    /// Stops a resource, if there is one, ignoring what the stop throws: a shutdown step that must
    /// not keep the others from running.
    ///
    /// @param <T> its type
    /// @param resource the resource, if any
    /// @param stop stops it
    /// @return `null`, for the field that held it
    public static <T> @Nullable T stopQuietly(final @Nullable T resource, final Consumer<? super T> stop) {
        if (resource != null) {
            try {
                stop.accept(resource);
            } catch (final RuntimeException e) {
                LOG.debug("Shutting down {}: {}", resource, e.toString());
            }
        }
        return null;
    }

    /// Whether a bundle of shared clients can be leased again: it was built against this context
    /// (T-0155: told apart by identity, since the test context cache can evict and rebuild one), and
    /// its canary, if it has one, passes.
    ///
    /// @param <T> the canary's type
    /// @param built whether the bundle was built
    /// @param boundTo the context it was built against
    /// @param context the context of the test now
    /// @param canary the client to check, if any
    /// @param healthy the check
    /// @return whether to keep the bundle
    @SuppressWarnings("ReferenceEquality") // the context is told apart by identity, as above
    public static <T> boolean reusable(final boolean built, final @Nullable Object boundTo, final Object context,
            final @Nullable T canary, final Predicate<? super T> healthy) {
        return built && boundTo == context && (canary == null || healthy.test(canary));
    }

    /// The shared resource if it passes a check; otherwise it is stopped (as [#stopQuietly] does)
    /// and dropped, for [#orStart] to replace.
    ///
    /// @param <T> its type
    /// @param resource the resource, if any
    /// @param healthy the check
    /// @param stop stops it
    /// @return `resource` if it passed, or `null`
    public static <T> @Nullable T keepIf(final @Nullable T resource, final Predicate<? super T> healthy,
            final Consumer<? super T> stop) {
        if (resource == null || healthy.test(resource)) {
            return resource;
        }
        return stopQuietly(resource, stop);
    }

    /// Stops every resource of a collection as [#stopQuietly] does, then empties it.
    ///
    /// @param <T> their type
    /// @param resources the resources
    /// @param stop stops one
    public static <T> void stopAllQuietly(final Collection<T> resources, final Consumer<? super T> stop) {
        for (final T resource : resources) {
            stopQuietly(resource, stop);
        }
        resources.clear();
    }

    /// Closes a resource, if there is one; what the close throws is the caller's.
    ///
    /// @param <T> its type
    /// @param resource the resource, if any
    /// @param close closes it
    /// @return `null`, for the field that held it
    public static <T> @Nullable T close(final @Nullable T resource, final Consumer<? super T> close) {
        if (resource != null) {
            close.accept(resource);
        }
        return null;
    }
}
