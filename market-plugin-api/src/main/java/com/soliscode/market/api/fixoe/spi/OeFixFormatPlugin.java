/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.io.IOException;
import java.io.InputStream;

import org.jspecify.annotations.Nullable;

/// Service Provider Interface implemented by every **order-entry** FIX dialect
/// plugin (F-040 / ADR-036). The bidirectional, session-layer analogue of
/// `MdFixFormatPlugin`: it both **decodes** inbound application messages
/// (`NewOrderSingle 35=D`, `OrderCancelRequest 35=F`,
/// `OrderCancelReplaceRequest 35=G`, `OrderMassCancelRequest 35=q`) and
/// **encodes** outbound application messages (`ExecutionReport 35=8`,
/// `OrderCancelReject 35=9`, `BusinessMessageReject 35=j`).
///
/// **Translation-only (Rule OEP-5 / ADR-029).** A plugin owns dialect-specific
/// translation only — tag numbers, wire-value ⇄ domain-enum mappings, price
/// scale, message structure. It MUST NOT build `MatchingCommand`s, touch the
/// order-context store, run pre-trade checks, or own the FIX session protocol;
/// those stay platform-owned and dialect-agnostic. The session/transport layer
/// (Logon, Heartbeat, ResendRequest, seq-num) is handled by the platform's Artio
/// session codecs — the plugin owns only application-message bytes.
///
/// **Lifecycle.** The platform calls [#manifest()] / [#dictionarySource()] /
/// [#capabilities()] at boot before [#start(OeStartupContext)]. After `start`
/// returns, the decode / encode methods may be invoked. [#stop()] is the last
/// call.
///
/// **Threading.** [#decodeApplicationMessage] runs on the Artio library poll
/// thread. The `encode*Body` methods run on several threads, possibly at once (the
/// library poll thread, the outbound event poller and timers among them), and the
/// venue does not lock around them. They MUST be thread-safe, and any state they
/// reuse MUST be one per thread: shared, it could put one client's report in
/// another's. A view given to an `encode*Body` method is valid only during that
/// call. Decode and encode MUST be allocation-free (reusable decode views, and
/// encode state that is none or one per thread). `start` / `stop` run on the
/// startup / shutdown thread.
///
/// **Wire-format ownership.** Inbound, the plugin OTF-decodes the supplied bytes
/// into a dialect-agnostic view and hands it to the [OeRequestSink]. Outbound, the
/// plugin writes only the application-message **body** (the bytes after
/// `35=<MsgType><SOH>`, including that prefix) into a caller-owned buffer; the
/// platform's framer adds the FIX session header (`8`/`9`/`34`/`49`/`52`/`56`,
/// plus `1128` for FIXT.1.1) and trailer (`10`) and sends via the Artio session.
///
/// **Plugin API version (ADR 051).** A plugin MUST implement [#pluginApiVersion()] with
/// `return PluginApiVersion.CURRENT;`. The venue loads a plugin only if that version is its own
/// (before the API's 1.0, no other version loads). No method has a default, so a plugin that
/// lacks one does not compile.
///
/// @see OePluginManifest
/// @see OeRequestSink
/// @see OeExecReportView
public interface OeFixFormatPlugin {

    /// Returns the immutable plugin identity.
    ///
    /// @return the immutable plugin identity; cached at boot, never called after boot
    OePluginManifest manifest();

    /// Returns the plugin API version this plugin was built against (ADR 051). Every plugin MUST
    /// implement it with `return PluginApiVersion.CURRENT;`: the compiler copies the constant into
    /// the plugin.
    ///
    /// @return the version, `0.1.n` before the API's 1.0
    String pluginApiVersion();

    /// Returns the dialect's FIX session dictionary XML.
    ///
    /// @return the dialect's FIX session dictionary XML (consumed + closed by the
    ///         platform at boot)
    /// @throws IOException if the resource cannot be opened
    InputStream dictionarySource() throws IOException;

    /// Returns the message types this plugin supports.
    ///
    /// @return the message types this plugin supports (Rule CAP-1); consulted at
    ///         boot and for inbound routing
    OeCapabilities capabilities();

    /// Initialises plugin-internal state (reusable decode views, and any per-thread encode state).
    /// Called once at boot before any decode/encode; an exception fails boot.
    ///
    /// @param ctx startup-time dependency surface; not retained past return
    /// @throws Exception if startup fails
    void start(OeStartupContext ctx) throws Exception;

    /// Releases plugin-held resources at shutdown; best-effort.
    ///
    /// @throws Exception if cleanup fails
    void stop() throws Exception;

    /// Decodes one inbound application message (OTF tag-walk) into a
    /// dialect-agnostic view and invokes the matching [OeRequestSink] callback.
    /// Runs on the Artio library poll thread; allocation-free.
    ///
    /// The bytes are the full FIX message (`8=…` header through the `10=` trailer);
    /// the plugin reads the application fields it needs. `buf` is heap-backed; a
    /// plugin wraps it in its own reusable buffer for parsing (no agrona type
    /// crosses this SPI, preserving the `market-api` layer boundary).
    ///
    /// @param msgType the Artio `messageType` (packed MsgType) of the message
    /// @param buf     the message bytes (heap array)
    /// @param offset  start offset within `buf`
    /// @param length  message length in bytes
    /// @param sink    the platform callback to receive the decoded view
    /// @return `true` if this plugin recognised + decoded the message (and called
    ///         the sink); `false` if the message type is not supported by this
    ///         dialect (the platform then emits a reject, Rule DEC-4)
    boolean decodeApplicationMessage(long msgType, byte[] buf, int offset, int length,
                                     OeRequestSink sink);

    /// Encodes an `ExecutionReport (35=8)` body into `out` starting at `offset`.
    /// Allocation-free; on any sending thread (see **Threading**).
    ///
    /// @param view read-only exec-report source
    /// @param out  caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow (nothing written)
    int encodeExecutionReportBody(OeExecReportView view, byte[] out, int offset);

    /// Encodes an `OrderCancelReject (35=9)` body into `out` starting at `offset`.
    ///
    /// @param view read-only cancel-reject source
    /// @param out  caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow
    int encodeOrderCancelRejectBody(OeCancelRejectView view, byte[] out, int offset);

    /// Encodes a `BusinessMessageReject (35=j)` body into `out` starting at
    /// `offset` — used for an inbound message the dialect cannot process (DEC-4).
    ///
    /// @param view read-only business-reject source
    /// @param out  caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow
    int encodeBusinessRejectBody(OeRejectView view, byte[] out, int offset);

    /// Encodes an `OrderMassCancelReport (35=r)` body into `out` starting at `offset`.
    ///
    /// @param view read-only mass-cancel-report source
    /// @param out  caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow
    int encodeMassCancelReportBody(OeMassCancelReportView view, byte[] out, int offset);

    /// Returns the dialect's throttle extension (Rule CAP-3): `null` exactly when
    /// [OeCapabilities#throttleExtension()] is `false`. A plugin whose two answers disagree refuses
    /// start-up.
    ///
    /// @return the extension, or `null`
    @Nullable OeThrottleExtension throttleExtension();
}
