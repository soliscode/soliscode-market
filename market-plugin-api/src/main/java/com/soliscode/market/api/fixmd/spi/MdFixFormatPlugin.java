/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import java.io.IOException;
import java.io.InputStream;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.api.plugin.PluginApiVersion;

/// Service Provider Interface implemented by every FIX market-data wire-format plugin.
///
/// **Lifecycle.** The platform calls [#manifest()] and [#dictionarySource()] at boot
/// before any [#start(StartupContext)]. After [#start(StartupContext)] returns, the
/// platform may invoke any of the encoder / framer / parser methods on the threads
/// documented per method. [#stop()] is the last call; no further methods are invoked
/// after [#stop()] returns.
///
/// **Threading.** Implementations must be safe under the following contract:
///   - body-encode methods (`encodeIncrementalRefreshBody`, `encodeSnapshotFullRefreshBody`,
///     `encodeTradePrintBody`, `encodeSecurityStatusBody`, `encodeTradingSessionStatusBody`) run
///     on the matching dispatch thread and MUST be allocation-free;
///   - {@code frameForSession} runs on a writer thread and MAY allocate;
///   - [#parseDialectMdReqExtensions] and [#encodeMdRequestReject] run on a QuickFIX/J
///     session thread and MAY allocate;
///   - [#start(StartupContext)] and [#stop()] run on the startup / shutdown thread.
///
/// **Allocation-free body encoders.** Each `encode*Body` method receives a caller-owned
/// `byte[]` buffer and an offset, writes the wire bytes for the FIX message body
/// (post-`8=BeginString` / pre-`10=Checksum`), and returns the number of bytes written.
/// On overflow the method MUST return `-1` and write nothing to the buffer. Plugins MUST
/// NOT allocate on these methods — encoder state is constructed once in
/// [#start(StartupContext)] and reused per call.
///
/// **Wire format ownership.** Plugins own the message body only. The platform's
/// {@code frameForSession} caller supplies the body bytes; the plugin's framer adds the
/// FIX standard header (BeginString, BodyLength, MsgType, MsgSeqNum, SenderCompID,
/// TargetCompID, SendingTime) and trailer (CheckSum) and returns the framed message.
///
/// **Plugin API version (ADR 051).** A plugin built against `market-plugin-api` 1.1.0 or later
/// MUST override [#pluginApiVersion()] with `return PluginApiVersion.CURRENT;`. The venue loads a
/// plugin only if that version is compatible with its own; one that does not override it declares
/// 1.0.0 and is loaded on any 1.x venue, and fails at its first call of a method its venue lacks.
///
/// @see PluginManifest
/// @see StartupContext
/// @see MdRejectReason
public interface MdFixFormatPlugin {

    /// Returns the immutable plugin identity and capability declaration. The platform
    /// caches the returned manifest at boot and MUST NOT call this method after boot.
    ///
    /// @return the plugin manifest
    PluginManifest manifest();

    /// Returns the plugin API version this plugin was built against (ADR 051). Every plugin built
    /// against 1.1.0 or later MUST override it with `return PluginApiVersion.CURRENT;`: the
    /// compiler copies the constant into the plugin. The default, [PluginApiVersion#BASELINE]
    /// (1.0.0), is what a plugin built before the method existed declares.
    ///
    /// @return the version, `MAJOR.MINOR.PATCH`
    default String pluginApiVersion() {
        return PluginApiVersion.BASELINE;
    }

    /// Returns the FIX dictionary XML used by this plugin. For a standalone plugin
    /// this is the full dictionary; for an overlay plugin this is the overlay fragment
    /// that the platform merges with its base plugin's dictionary at boot. Called
    /// exactly once per plugin during boot. The platform consumes and closes the
    /// returned stream.
    ///
    /// @return an `InputStream` over the dictionary XML
    /// @throws IOException if the resource cannot be opened or read
    InputStream dictionarySource() throws IOException;

    /// Initialises plugin-internal state. Called once per plugin during boot, after
    /// dictionaries are merged but before any encoder / framer / parser method is
    /// invoked. Exceptions thrown here fail the platform boot.
    ///
    /// @param ctx startup-time dependency surface; not retained past method return
    /// @throws Exception if startup fails for any reason
    void start(StartupContext ctx) throws Exception;

    /// Releases plugin-held resources. Called once per plugin at platform shutdown
    /// after all in-flight encoders have drained. Best-effort: exceptions are logged
    /// but do not abort shutdown.
    ///
    /// @throws Exception if cleanup fails
    void stop() throws Exception;

    /// Encodes a FIX `MarketDataIncrementalRefresh (35=X)` body into `buf` starting at
    /// `offset`. Invoked on the matching dispatch thread; allocation-free.
    ///
    /// @param event   read-only delta event
    /// @param buf     caller-owned byte buffer
    /// @param offset  starting offset within `buf`
    /// @return number of bytes written, or `-1` on overflow (nothing written)
    int encodeIncrementalRefreshBody(IncrementalRefreshEvent event, byte[] buf, int offset);

    /// Returns the byte offset, **relative to the body's `offset` parameter**, where the
    /// substrate must splice `262=<mdReqId><SOH>` into the body bytes produced by the
    /// most recent `encodeBody*` call. Returns `-1` when no splice is required — either
    /// the body already includes `262=` inline, or the message type does not carry
    /// `MDReqID` (e.g. `35=h TradingSessionStatus`).
    ///
    /// **Contract**:
    ///   - MUST be called on the same thread that invoked the preceding `encodeBody*`
    ///     call (the matching dispatch thread), and before any subsequent `encodeBody*`
    ///     call on the same plugin instance.
    ///   - The returned value reflects only the most recent encode; the plugin MUST
    ///     reset its internal record at the start of each `encodeBody*` call so a stale
    ///     value never leaks across calls.
    ///   - The plugin MUST NOT write any bytes at the splice position — the substrate
    ///     inserts `262=<mdReqId><SOH>` verbatim there. The byte at the splice position
    ///     in the plugin's output is whatever field follows `MDReqID` in the dialect's
    ///     ordering.
    ///   - Idempotent within a single encode-fan-out cycle: repeated calls between two
    ///     `encodeBody*` calls return the same value.
    ///
    /// The default implementation returns `-1`, meaning the substrate falls back to
    /// the no-splice path (writes body bytes verbatim). Overlay plugins and overlays
    /// that do not need splice support inherit this default.
    ///
    /// @return splice offset within the most recent body, or `-1` for no splice
    default int lastMdReqIdSpliceOffset() {
        return -1;
    }

    /// Encodes a FIX `MarketDataSnapshotFullRefresh (35=W)` body. Invoked on the
    /// matching dispatch thread; allocation-free.
    ///
    /// @param event   read-only snapshot event
    /// @param buf     caller-owned byte buffer
    /// @param offset  starting offset within `buf`
    /// @return number of bytes written, or `-1` on overflow
    int encodeSnapshotFullRefreshBody(SnapshotEvent event, byte[] buf, int offset);

    /// Encodes a FIX `MarketDataIncrementalRefresh (35=X)` trade-print body (single
    /// MDEntryType=2 entry). Invoked on the matching dispatch thread; allocation-free.
    ///
    /// @param event   read-only trade event
    /// @param buf     caller-owned byte buffer
    /// @param offset  starting offset within `buf`
    /// @return number of bytes written, or `-1` on overflow
    int encodeTradePrintBody(TradePrintEvent event, byte[] buf, int offset);

    /// Encodes a FIX `SecurityStatus (35=f)` body. Invoked on the matching dispatch
    /// thread; allocation-free.
    ///
    /// @param event   read-only security-state event
    /// @param buf     caller-owned byte buffer
    /// @param offset  starting offset within `buf`
    /// @return number of bytes written, or `-1` on overflow
    int encodeSecurityStatusBody(SecurityStatusEvent event, byte[] buf, int offset);

    /// Encodes a FIX `TradingSessionStatus (35=h)` body. Invoked on the matching
    /// dispatch thread; allocation-free.
    ///
    /// @param event   read-only system-event view
    /// @param buf     caller-owned byte buffer
    /// @param offset  starting offset within `buf`
    /// @return number of bytes written, or `-1` on overflow
    int encodeTradingSessionStatusBody(TradingSessionStatusEvent event, byte[] buf, int offset);

    /// Parses dialect-specific MDReqGrp extension fields from an inbound
    /// `MarketDataRequest (35=V)` and returns an opaque, immutable state object that
    /// the platform stores per-subscription and hands back on every subsequent encode
    /// (via `event.pluginLocalState()`). Returns `null` when the plugin has no
    /// dialect extensions to record. Invoked on a QuickFIX/J session thread; MAY
    /// allocate.
    ///
    /// @param session  inbound session
    /// @param request  read-only view over the parsed `35=V` message
    /// @return opaque per-subscription state, or `null`
    @Nullable Object parseDialectMdReqExtensions(Session session, MdRequestView request);

    /// Encodes a FIX `MarketDataRequestReject (35=Y)` for the given canonical reason
    /// and `MDReqID`. Plugins translate [MdRejectReason] values to dialect-specific
    /// `MDReqRejReason (281)` codes. Invoked on a QuickFIX/J session thread; MAY
    /// allocate.
    ///
    /// @param session    session being rejected
    /// @param reason     canonical platform-side rejection reason
    /// @param mdReqId    `MDReqID (262)` value being rejected
    /// @param outBuf     output buffer
    /// @param outOffset  starting offset within `outBuf`
    /// @return number of bytes written to `outBuf`, or `-1` on overflow
    int encodeMdRequestReject(Session session, MdRejectReason reason,
                              CharSequence mdReqId, byte[] outBuf, int outOffset);
}
