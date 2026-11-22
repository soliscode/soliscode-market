/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;

/// Where a configured session's FIXP state and its FIXP sessions' stores come from (Feature 042
/// design §3.4, §3.6): in memory for Topology A ([#inMemory]), in mapped files under the session
/// persistence path for B and C ([#mapped], [FixpFiles]).
///
/// Thread safety: the implementations are stateless; each call is made under the FIXP session's
/// lock or at start-up.
public interface FixpStores {

    /// A store file's name ends so.
    String STORE_SUFFIX = ".dat";

    /// Returns Topology A's stores: on the heap, for as long as the process lives.
    ///
    /// @param geometry each store's size
    /// @param evictionListener told of each message evicted unwritten
    /// @return the stores
    static FixpStores inMemory(final Geometry geometry, final FixpEvictionListener evictionListener) {
        return new FixpStores() {
            @Override
            public FixpSessionState state(final String compId) {
                return FixpSessionState.inMemory();
            }

            @Override
            public boolean exists(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                return false;
            }

            @Override
            public @Nullable UUID find(final String compId) {
                return null;
            }

            @Override
            public FixpMessageStore open(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                return create(compId, sessionIdHigh, sessionIdLow);
            }

            @Override
            public FixpMessageStore create(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                return InMemoryFixpMessageStore.create(compId, evictionListener, geometry, sessionIdHigh,
                        sessionIdLow);
            }

            @Override
            public void delete(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                // The heap's store goes with its last reference.
            }

            @Override
            public void prune(final String compId, final boolean keep, final long sessionIdHigh,
                    final long sessionIdLow) {
                // Nothing outlives the process.
            }
        };
    }

    /// Returns Topologies B and C's stores: mapped files that a restart reopens (RTX-6).
    ///
    /// @param sessionPath the session persistence path
    /// @param geometry the size of each store created
    /// @param evictionListener told of each message evicted unwritten
    /// @return the stores
    static FixpStores mapped(final Path sessionPath, final Geometry geometry,
            final FixpEvictionListener evictionListener) {
        return new FixpStores() {
            @Override
            public FixpSessionState state(final String compId) {
                return FixpSessionState.open(FixpFiles.state(sessionPath, compId));
            }

            @Override
            public boolean exists(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                return Files.isRegularFile(FixpFiles.store(sessionPath, compId, sessionIdHigh, sessionIdLow));
            }

            @Override
            public @Nullable UUID find(final String compId) {
                Path directory = FixpFiles.sessionDirectory(sessionPath, compId);
                try (Stream<Path> files = Files.list(directory)) {
                    return files.filter(Files::isRegularFile).map(file -> file.getFileName().toString())
                            .filter(name -> name.endsWith(STORE_SUFFIX)).sorted()
                            .map(name -> parse(name.substring(0, name.length() - STORE_SUFFIX.length())))
                            .filter(Objects::nonNull).findFirst().orElse(null);
                } catch (final IOException e) {
                    throw new UncheckedIOException("FIXP: cannot list " + directory, e);
                }
            }

            private static @Nullable UUID parse(final String name) {
                try {
                    return UUID.fromString(name);
                } catch (final IllegalArgumentException e) {
                    return null;
                }
            }

            @Override
            public FixpMessageStore open(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                return MappedFixpMessageStore.open(compId, evictionListener,
                        FixpFiles.store(sessionPath, compId, sessionIdHigh, sessionIdLow), geometry, sessionIdHigh,
                        sessionIdLow);
            }

            @Override
            public FixpMessageStore create(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                delete(compId, sessionIdHigh, sessionIdLow);
                return open(compId, sessionIdHigh, sessionIdLow);
            }

            @Override
            public void delete(final String compId, final long sessionIdHigh, final long sessionIdLow) {
                Path file = FixpFiles.store(sessionPath, compId, sessionIdHigh, sessionIdLow);
                try {
                    Files.deleteIfExists(file);
                } catch (final IOException e) {
                    throw new UncheckedIOException("FIXP: cannot delete the store " + file, e);
                }
            }

            @Override
            public void prune(final String compId, final boolean keep, final long sessionIdHigh,
                    final long sessionIdLow) {
                Path directory = FixpFiles.sessionDirectory(sessionPath, compId);
                Path kept = FixpFiles.store(sessionPath, compId, sessionIdHigh, sessionIdLow);
                Path stateFile = FixpFiles.state(sessionPath, compId);
                try (Stream<Path> files = Files.list(directory)) {
                    for (final Path file : (Iterable<Path>) files::iterator) {
                        if (Files.isRegularFile(file) && !file.equals(stateFile) && !(keep && file.equals(kept))) {
                            LoggerFactory.getLogger(FixpStores.class).warn(
                                    "FIXP {}: removing {}, left by a Negotiate stopped part way", compId, file);
                            delete(file);
                        }
                    }
                } catch (final IOException e) {
                    throw new UncheckedIOException("FIXP: cannot list " + directory, e);
                }
            }

            private void delete(final Path file) {
                try {
                    Files.deleteIfExists(file);
                } catch (final IOException e) {
                    throw new UncheckedIOException("FIXP: cannot remove " + file, e);
                }
            }
        };
    }

    /// Opens a configured session's state, creating it with no FIXP session if there is none.
    ///
    /// @param compId the configured session's client CompID
    /// @return the state
    FixpSessionState state(String compId);

    /// Returns whether a FIXP session's store file is there.
    ///
    /// @param compId the configured session's client CompID
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return whether it is
    boolean exists(String compId, long sessionIdHigh, long sessionIdLow);

    /// Returns the id of a store file of the configured session, the first by name, or `null` with
    /// none: the one a stop between the two halves of the state's id leaves unnamed.
    ///
    /// @param compId the configured session's client CompID
    /// @return the id, or `null`
    @Nullable UUID find(String compId);

    /// Opens a FIXP session's store, as a restart finds it (created empty if absent).
    ///
    /// @param compId the configured session's client CompID
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return the store
    FixpMessageStore open(String compId, long sessionIdHigh, long sessionIdLow);

    /// Creates a new FIXP session's store, empty: whatever a process stopped part way through a
    /// Negotiate left under the id is removed first (an id never answered was not taken).
    ///
    /// @param compId the configured session's client CompID
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return the store
    FixpMessageStore create(String compId, long sessionIdHigh, long sessionIdLow);

    /// Removes every store file of a configured session but its current FIXP session's: what a
    /// process stopped part way through a Negotiate left (start-up).
    ///
    /// @param compId the configured session's client CompID
    /// @param keep whether the configured session has a current FIXP session, whose store is kept
    /// @param sessionIdHigh its id's high 64 bits
    /// @param sessionIdLow its id's low 64 bits
    void prune(String compId, boolean keep, long sessionIdHigh, long sessionIdLow);

    /// Removes a superseded FIXP session's store, closed before.
    ///
    /// @param compId the configured session's client CompID
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    void delete(String compId, long sessionIdHigh, long sessionIdLow);
}
