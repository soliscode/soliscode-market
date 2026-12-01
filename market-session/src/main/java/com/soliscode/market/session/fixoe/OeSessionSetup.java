/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.SessionIdStrategy;

/// T-0182 (Feature 040 §6.2): what the order-entry engine, its library, the dialects, the daily reset
/// and the lookups must agree on: the FIX versions (`BeginString`s) the engine has a session
/// dictionary for, how a session's key is made, and how its version is read. It is made once, and
/// given to each of them, so that none decides it separately.
///
/// - [#byVersion]: FIXT.1.1 beside the engine's own version, and a session for each version
///   ([VersionedSessionIdStrategy]).
/// - [#oneVersion]: the engine's own version alone, and Artio's own key. A process with session
///   replication has this until #491.
///
/// Drop copy has none of it: it keeps Artio's key and the engine's own version.
///
/// Thread safety: immutable.
public final class OeSessionSetup {

    /// The `BeginString` of a FIXT.1.1 session.
    public static final String FIXT_1_1 = "FIXT.1.1";
    /// The one application version (`ApplVerID`) of a FIXT.1.1 order-entry session: FIX 5.0 SP2.
    public static final String FIXT_APPL_VER_ID = "9";

    private final List<String> versions;
    private final boolean keyHasVersion;

    private OeSessionSetup(final List<String> versionsArg, final boolean keyHasVersionArg) {
        this.versions = versionsArg;
        this.keyHasVersion = keyHasVersionArg;
    }

    /// Creates the setup of a process with no session replication.
    ///
    /// @param engineVersion the `BeginString` of the engine's default session dictionary
    /// @return the setup
    public static OeSessionSetup byVersion(final String engineVersion) {
        return new OeSessionSetup(Stream.of(engineVersion, FIXT_1_1).distinct().sorted().toList(), true);
    }

    /// Creates the setup of a process with one version and Artio's own key.
    ///
    /// @param version the one version
    /// @return the setup
    public static OeSessionSetup oneVersion(final String version) {
        return new OeSessionSetup(List.of(Objects.requireNonNull(version, "version")), false);
    }

    /// Returns the versions the engine has a session dictionary for, sorted.
    ///
    /// @return the `BeginString`s
    public List<String> versions() {
        return versions;
    }

    /// Returns whether the engine needs Artio's FIXT.1.1 dictionary, beside its default.
    ///
    /// @return whether it accepts FIXT.1.1 sessions
    public boolean acceptsFixt() {
        return versions.contains(FIXT_1_1);
    }

    /// Returns a new key strategy. The engine and its library have one each: Artio's is not safe for
    /// both their threads.
    ///
    /// @return the strategy
    public SessionIdStrategy newKeyStrategy() {
        return keyHasVersion ? new VersionedSessionIdStrategy() : SessionIdStrategy.senderAndTarget();
    }

    /// Returns an order-entry session's version. It is never taken from `Session.beginString()`,
    /// which comes from the dictionary Artio gave the session.
    ///
    /// @param key the session's key
    /// @return its `BeginString`; empty, which is no version, if the key should have one and has not
    public String versionOf(final CompositeKey key) {
        if (!keyHasVersion) {
            return versions.getFirst();
        }
        String version = key.localLocationId();
        return version != null ? version : "";
    }

    /// Returns the local location id that makes a lookup (`FixEngine.lookupSessionId`) find the
    /// session of a version.
    ///
    /// @param version the version
    /// @return the local location id, or `null` where the key has no version
    public @Nullable String lookupLocationId(final String version) {
        return keyHasVersion ? version : null;
    }

    /// Returns whether a session can have this dialect's version.
    ///
    /// @param dialect the dialect
    /// @return whether the engine has its session dictionary
    boolean hasSessionDictionary(final OeSessionDialects.Dialect dialect) {
        return versions.contains(dialect.beginString());
    }

    /// Returns whether a session can have this dialect: the engine has its session dictionary and,
    /// for FIXT.1.1, its application version is the one supported.
    ///
    /// @param dialect the dialect
    /// @return whether it can be bound
    boolean canBind(final OeSessionDialects.Dialect dialect) {
        return hasSessionDictionary(dialect)
                && (!FIXT_1_1.equals(dialect.beginString()) || FIXT_APPL_VER_ID.equals(dialect.applVerIdText()));
    }
}
