/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeCapabilities;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.dialect.SessionDialectResolver.ResolutionResult;

/// T-0181 (Feature 040 Rules NEG-1, NEG-3, NEG-5): each order-entry session's dialect.
///
/// **At Logon** ([#onLogon], on the order-entry engine's framer thread), with negotiation on
/// (`SessionLayerFeature.OE_DIALECT_NEGOTIATION`), the Logon is resolved by the
/// [SessionDialectResolver], and one resolving to a dialect whose `BeginString` has no session
/// dictionary on the order-entry engine is refused (FIXT.1.1 until T-0182, FIX.4.2 until T-0183);
/// off, its `BeginString` must be the default dialect's. A Logon that passes is recorded for its
/// connection.
///
/// **At a hand-over** ([#onAcquired], on the library poll thread) the session is bound, in order, to:
///   1. its connection's Logon record, taken;
///   2. else the binding this process already holds for the session id, kept (a hand-back after a
///      library stall, a re-acquisition while held offline); the default is held as no entry, so a
///      session on the default is resolved again, to the same dialect;
///   3. else the dialect resolved now (no binding in this process: held at start-up, a spare's first
///      takeover), which must have the session's `BeginString`; if it does not, the default.
///
/// A Logon reaching a session the library already holds ([#onLogonWithoutAcquisition], from Artio's
/// `onSessionStart`) takes its connection's record too. The switch is fixed at start-up, so rule 3
/// resolves what the session's Logon resolved.
///
/// **Threads.** The Logon records are a concurrent map by connection id. The binding table is copy-on-write: the
/// order-entry poll thread is its only writer and publishes each new table with a volatile write;
/// the sending threads read it with no lock and no allocation ([#forSession]). A binding is never
/// removed; an id with no binding has the default dialect.
public final class OeSessionDialects {

    private static final Logger LOG = LoggerFactory.getLogger(OeSessionDialects.class);

    private final Map<String, Dialect> byFormatId;
    private final Dialect defaultDialect;
    private final @Nullable SessionDialectResolver resolver;
    private final boolean negotiation;
    private final Set<String> beginStrings;
    private final Set<String> sessionBeginStrings;
    private final int maxBodyBytes;
    private final ConcurrentHashMap<Long, String> logons = new ConcurrentHashMap<>();
    private volatile Long2ObjectHashMap<Dialect> bySessionId = new Long2ObjectHashMap<>();

    /// Creates the table over the loaded dialects.
    ///
    /// @param plugins the loaded dialect plugins (their proxies), in load order
    /// @param defaultFormatId `market.oe-fix.default-dialect`
    /// @param resolverArg the order-entry dialect resolver; `null` only where negotiation never runs
    /// @param negotiationArg whether negotiation is on (`OE_DIALECT_NEGOTIATION` at start-up)
    /// @param sessionBeginStringsArg the `BeginString`s the order-entry engine has a session dictionary for
    /// @throws IllegalArgumentException if no plugin has the default format id, or the default
    ///         dialect's `BeginString` has no session dictionary
    public OeSessionDialects(final List<OeFixFormatPlugin> plugins, final String defaultFormatId,
            final @Nullable SessionDialectResolver resolverArg, final boolean negotiationArg,
            final Set<String> sessionBeginStringsArg) {
        Map<String, Dialect> dialects = new HashMap<>();
        Set<String> begins = new LinkedHashSet<>();
        int maxBody = 0;
        for (final OeFixFormatPlugin plugin : plugins) {
            Dialect d = new Dialect(plugin);
            dialects.put(d.formatId(), d);
            begins.add(d.beginString());
            maxBody = Math.max(maxBody, d.bodyCapacity());
        }
        Dialect fallback = dialects.get(defaultFormatId);
        if (fallback == null) {
            throw new IllegalArgumentException("No order-entry dialect loaded for the default '" + defaultFormatId
                    + "'; loaded: " + dialects.keySet());
        }
        this.sessionBeginStrings = Set.copyOf(sessionBeginStringsArg);
        if (!sessionBeginStrings.contains(fallback.beginString())) {
            throw new IllegalArgumentException("The default order-entry dialect '" + defaultFormatId
                    + "' has BeginString " + fallback.beginString() + ", for which the order-entry engine has no "
                    + "session dictionary (it has " + sessionBeginStrings + "); it is not supported yet");
        }
        this.byFormatId = Map.copyOf(dialects);
        this.defaultDialect = fallback;
        this.resolver = resolverArg;
        this.negotiation = negotiationArg;
        this.beginStrings = Set.copyOf(begins);
        this.maxBodyBytes = maxBody;
    }

    /// Creates a table with the one dialect and no negotiation (tests, tools).
    ///
    /// @param plugin the dialect
    /// @return the table
    public static OeSessionDialects single(final OeFixFormatPlugin plugin) {
        return new OeSessionDialects(List.of(plugin), plugin.manifest().formatId(), null, false,
                Set.of(plugin.manifest().beginString()));
    }

    /// Returns the default dialect, which a session with no binding uses.
    ///
    /// @return the default dialect
    public Dialect defaultDialect() {
        return defaultDialect;
    }

    /// Returns the dialect bound to a session, or the default if none is. No lock, no allocation.
    ///
    /// @param sessionId the Artio session id
    /// @return its dialect
    public Dialect forSession(final long sessionId) {
        Dialect d = bySessionId.get(sessionId);
        return d != null ? d : defaultDialect;
    }

    /// Returns the `BeginString`s of the loaded dialects.
    ///
    /// @return the distinct `BeginString`s
    public Set<String> beginStrings() {
        return beginStrings;
    }

    /// Returns the largest body a loaded dialect encodes, for the senders' buffers.
    ///
    /// @return the largest body capacity in bytes
    public int maxBodyBytes() {
        return maxBodyBytes;
    }

    /// A Logon has passed its credential checks: decides its dialect, and records it for the
    /// connection. Called on the engine's framer thread.
    ///
    /// @param compId the client's CompID (`SenderCompID` of the Logon)
    /// @param beginString the Logon's `BeginString`
    /// @param defaultApplVerId its `DefaultApplVerID (1137)`, or `null`
    /// @param connectionId the Logon's connection
    /// @return `null` if accepted; [LogonRefusal#silent()] to refuse it with no Logout (negotiation
    ///         off, another `BeginString`); else the refusal with its `Text (58)`
    public @Nullable LogonRefusal onLogon(final String compId, final String beginString,
            final @Nullable String defaultApplVerId, final long connectionId) {
        final String formatId;
        if (negotiation && resolver != null) {
            // A Logon to a dialect with no session dictionary is refused before the resolver's
            // ApplVerID check, which cannot read DefaultApplVerID without a FIXT.1.1 dictionary.
            Dialect mapped = byFormatId.get(resolver.resolveFormatId(compId).orElse(""));
            if (mapped != null && !hasSessionDictionary(mapped) && mapped.beginString().equals(beginString)) {
                return unsupported(mapped);
            }
            ResolutionResult result = resolver.resolveAtLogon(compId, beginString, defaultApplVerId);
            if (result instanceof ResolutionResult.RejectLogout reject) {
                return new LogonRefusal(reject.reasonText());
            }
            formatId = ((ResolutionResult.BoundTo) result).formatId();
            Dialect resolved = byFormatId.get(formatId);
            if (resolved == null) {
                return new LogonRefusal("DIALECT_NOT_LOADED: " + formatId);
            }
            if (!hasSessionDictionary(resolved)) {
                return unsupported(resolved);
            }
        } else {
            if (!defaultDialect.beginString().equals(beginString)) {
                return LogonRefusal.silent();
            }
            formatId = defaultDialect.formatId();
        }
        logons.put(connectionId, formatId);
        return null;
    }

    /// Returns whether the order-entry engine has a session dictionary for a dialect's `BeginString`:
    /// a session's application messages and its session protocol must speak one version.
    ///
    /// @param dialect the dialect
    /// @return whether it can be bound
    public boolean hasSessionDictionary(final Dialect dialect) {
        return sessionBeginStrings.contains(dialect.beginString());
    }

    /// Returns a loaded dialect.
    ///
    /// @param formatId its format id
    /// @return the dialect, or `null` if none is loaded with it
    public @Nullable Dialect byFormatId(final String formatId) {
        return byFormatId.get(formatId);
    }

    /// A dialect with no session dictionary is refused (FIXT.1.1 until T-0182, FIX.4.2 until T-0183).
    private static LogonRefusal unsupported(final Dialect dialect) {
        return new LogonRefusal("UNSUPPORTED_DIALECT: " + dialect.beginString() + " order entry ("
                + dialect.formatId() + ") is not supported");
    }

    /// A connection closed: its Logon record, if still there, is dropped. Called on the engine's
    /// framer thread.
    ///
    /// @param connectionId the closed connection
    public void onConnectionClosed(final long connectionId) {
        logons.remove(connectionId);
    }

    /// Returns whether negotiation is on.
    ///
    /// @return whether `OE_DIALECT_NEGOTIATION` was on at start-up
    public boolean negotiation() {
        return negotiation;
    }

    /// Binds a session the order-entry library has acquired (rules 1 to 3). Called on the library
    /// poll thread, before the session is held offline or registered.
    ///
    /// @param sessionId the Artio session id
    /// @param compId the client's CompID
    /// @param connectionId the session's connection id
    /// @param sessionBeginString the session's `BeginString`
    /// @return `null`, or why the dialect resolved could not be bound (the default was bound instead)
    public @Nullable String onAcquired(final long sessionId, final String compId, final long connectionId,
            final String sessionBeginString) {
        Dialect logon = takeLogon(connectionId);
        if (logon != null) {
            bind(sessionId, logon);
            return null;
        }
        if (bySessionId.containsKey(sessionId)) {
            return null;
        }
        Dialect resolved = resolve(compId);
        if (!resolved.beginString().equals(sessionBeginString)) {
            bind(sessionId, defaultDialect);
            String why = "dialect " + resolved.formatId() + " has BeginString " + resolved.beginString()
                    + " but the session has " + sessionBeginString;
            LOG.error("Order-entry session {} ({}): {}; the default dialect {} is bound", sessionId, compId, why,
                    defaultDialect.formatId());
            return why;
        }
        bind(sessionId, resolved);
        return null;
    }

    /// A Logon reached a session the library already holds (Artio's `onSessionStart`): its record,
    /// if it is this connection's, is bound. A reset while connected finds none and keeps the binding.
    /// Called on the library poll thread.
    ///
    /// @param sessionId the Artio session id
    /// @param connectionId the session's connection id
    public void onLogonWithoutAcquisition(final long sessionId, final long connectionId) {
        Dialect logon = takeLogon(connectionId);
        if (logon != null) {
            bind(sessionId, logon);
        }
    }

    private @Nullable Dialect takeLogon(final long connectionId) {
        String formatId = logons.remove(connectionId);
        return formatId != null ? byFormatId.get(formatId) : null;
    }

    private Dialect resolve(final String compId) {
        if (!negotiation || resolver == null) {
            return defaultDialect;
        }
        Dialect d = byFormatId.get(resolver.resolveFormatId(compId).orElse(""));
        return d != null ? d : defaultDialect;
    }

    /// An absent entry is the default dialect: so the table is copied only for another dialect, or to
    /// replace one (with negotiation off, never).
    private void bind(final long sessionId, final Dialect dialect) {
        Long2ObjectHashMap<Dialect> current = bySessionId;
        Dialect existing = current.get(sessionId);
        if (existing == dialect || (existing == null && dialect == defaultDialect)) {
            return;
        }
        Long2ObjectHashMap<Dialect> next = new Long2ObjectHashMap<>(current);
        next.put(sessionId, dialect);
        bySessionId = next;
        LOG.info("Order-entry session {} bound to dialect {}", sessionId, dialect.formatId());
    }

    /// Returns how many sessions are bound to a dialect other than the default (tests).
    ///
    /// @return the entries of the binding table
    int boundSessions() {
        return bySessionId.size();
    }

    /// Returns the loaded dialects' format ids.
    ///
    /// @return the format ids
    public List<String> formatIds() {
        return new ArrayList<>(byFormatId.keySet());
    }

    /// Why a Logon is refused: with a `Logout` carrying `text`, or, when `text` is empty, with no
    /// `Logout` (Artio's plain reject).
    ///
    /// @param text the `Text (58)`; empty for a silent refusal
    public record LogonRefusal(String text) {

        private static final LogonRefusal SILENT = new LogonRefusal("");

        /// Validates the text is present.
        public LogonRefusal {
            Objects.requireNonNull(text, "text");
        }

        /// Returns the refusal with no `Logout`.
        ///
        /// @return the silent refusal
        public static LogonRefusal silent() {
            return SILENT;
        }

        /// Returns whether the refusal sends no `Logout`.
        ///
        /// @return whether silent
        public boolean isSilent() {
            return text.isEmpty();
        }
    }

    /// One dialect, with what its senders and its reject need, computed once.
    public static final class Dialect {
        private static final int DEFAULT_BODY_BYTES = 8 * 1024;

        private final OeFixFormatPlugin plugin;
        private final String formatId;
        private final String beginString;
        private final byte[] beginStringPrefix;
        private final byte[] applVerId;
        private final OeCapabilities capabilities;
        private final String unsupportedText;
        private final int bodyCapacity;

        Dialect(final OeFixFormatPlugin pluginArg) {
            OePluginManifest manifest = pluginArg.manifest();
            this.plugin = pluginArg;
            this.formatId = manifest.formatId();
            this.beginString = manifest.beginString();
            this.beginStringPrefix = ("8=" + beginString).getBytes(StandardCharsets.US_ASCII);
            this.applVerId = manifest.applVerId().orElse("").getBytes(StandardCharsets.US_ASCII);
            this.capabilities = pluginArg.capabilities();
            this.unsupportedText = "Unsupported message type for dialect " + formatId;
            this.bodyCapacity = manifest.maxBodyBytes() > 0 ? manifest.maxBodyBytes() : DEFAULT_BODY_BYTES;
        }

        /// Returns the plugin.
        ///
        /// @return the plugin
        public OeFixFormatPlugin plugin() {
            return plugin;
        }

        /// Returns the format id.
        ///
        /// @return the format id
        public String formatId() {
            return formatId;
        }

        /// Returns the `BeginString`.
        ///
        /// @return the `BeginString`
        public String beginString() {
            return beginString;
        }

        /// Returns the framer's `8=<BeginString>` bytes. Not to be changed.
        ///
        /// @return the prefix bytes
        public byte[] beginStringPrefix() {
            return beginStringPrefix;
        }

        /// Returns the `ApplVerID` bytes, empty for a non-FIXT dialect. Not to be changed.
        ///
        /// @return the application version bytes
        public byte[] applVerId() {
            return applVerId;
        }

        /// Returns whether the dialect is FIXT.1.1.
        ///
        /// @return whether FIXT.1.1
        public boolean isFixt() {
            return applVerId.length > 0;
        }

        /// Returns whether the dialect decodes an inbound message type.
        ///
        /// @param msgType the `MsgType (35)` value
        /// @return whether it is declared in its capabilities
        public boolean supportsInbound(final String msgType) {
            return capabilities.supportsInbound(msgType);
        }

        /// Returns the `Text (58)` of the reject of a message type it does not support.
        ///
        /// @return the text
        public String unsupportedText() {
            return unsupportedText;
        }

        /// Returns the body buffer size its encodes need.
        ///
        /// @return the size in bytes
        public int bodyCapacity() {
            return bodyCapacity;
        }

        @Override
        public String toString() {
            return formatId;
        }
    }
}
