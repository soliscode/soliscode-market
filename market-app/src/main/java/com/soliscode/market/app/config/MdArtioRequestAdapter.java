/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataProfile;
import com.soliscode.market.marketdata.fixmd.MdArtioFixFramer;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes;
import com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard.Fix50Sp2StandardPlugin;
import com.soliscode.market.marketdata.fixmd.reject.MdRejectReasonValues;
import com.soliscode.market.session.SessionOutboundWriter;

import io.aeron.Publication;
import uk.co.real_logic.artio.session.Session;

/// T-0121 — production [MdRequestReceiver] that wires Artio's decoded
/// `35=V` into the F-038 acceptor bridge.
///
/// Replaces [LoggingMdRequestReceiver]. Responsibilities (parallel to the
/// legacy QFJ-side `MarketDataFIXAcceptor.handleMarketDataRequest`):
///
///   - resolve `Symbol` → `instrumentId` via [DepthCacheStore];
///   - apply admission gates (incremental disabled, unknown symbol,
///     per-session subscription cap, max symbols per request, missing
///     dialect binding) and emit `35=Y MarketDataRequestReject` on each
///     reject path;
///   - on success, delegate to [MdFixAcceptorBridge#onSubscribeArtio]
///     or [MdFixAcceptorBridge#onUnsubscribeArtio];
///   - on session disconnect, delegate to
///     [MdFixAcceptorBridge#onSessionDisconnectArtio] and drop the
///     session's contribution to the local per-session subscription
///     counter.
///
/// **Threading.** All callbacks run on the FixLibrary poll thread (one
/// shared thread for the MD acceptor — see
/// [MdArtioLibraryConfiguration.LibraryPoller]). The reusable reject
/// framer + body buffer assume single-threaded ownership.
public final class MdArtioRequestAdapter implements MdRequestReceiver {

    private static final Logger LOG = LoggerFactory.getLogger(MdArtioRequestAdapter.class);

    private static final byte SOH = 0x01;
    private static final byte[] MSG_TYPE_REJECT = "35=Y".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_262 = "262=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_281 = "281=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_58 = "58=".getBytes(StandardCharsets.US_ASCII);

    // MDReqRejReason (281) is a single character with a closed set of FIX 4.4 values and no
    // "other" (T-0217). Each reject path uses the closest value, or none where nothing fits:
    // the field is optional and Text (58) always says what happened.
    /// `0`: unknown symbol.
    private static final char REJ_UNKNOWN_SYMBOL = MdRejectReasonValues.FIX44_UNKNOWN_SYMBOL;
    /// `2` (insufficient bandwidth): the request exceeds one of the venue's limits, on
    /// subscriptions per session or on symbols per request.
    private static final char REJ_LIMIT_EXCEEDED = MdRejectReasonValues.FIX44_INSUFFICIENT_BANDWIDTH;
    /// `6`: the venue does not offer the requested `MDUpdateType`, either because its
    /// delivery model has no such stream (T-0216) or because the incremental feed is off.
    private static final char REJ_UNSUPPORTED_MD_UPDATE_TYPE = MdRejectReasonValues.FIX44_UNSUPPORTED_MD_UPDATE_TYPE;
    /// `8`: the request lists an `MDEntryType` the venue does not publish, or none it does
    /// (T-0216).
    private static final char REJ_UNSUPPORTED_MD_ENTRY_TYPE = MdRejectReasonValues.FIX44_UNSUPPORTED_MD_ENTRY_TYPE;
    /// No `281`: the session has no market-data dialect bound, a venue configuration fault
    /// that none of the FIX 4.4 reasons describes.
    private static final char REJ_NO_REASON = MdRejectReasonValues.FIX44_NONE;

    /// T-0175 — FIXT.1.1 `BeginString (8)` field bytes for framing the `35=BX`
    /// ApplicationMessageRequestAck (sent only on FIXT.1.1 sessions).
    private static final byte[] BEGIN_STRING_FIXT11 = "8=FIXT.1.1".getBytes(StandardCharsets.US_ASCII);
    /// T-0175 — `ApplVerID (1128) = 9` (FIX 5.0 SP2) for the `35=BX` header.
    private static final byte[] APPL_VER_ID_FIX50SP2 = "9".getBytes(StandardCharsets.US_ASCII);
    /// `MsgType (35) = BX` packed little-endian as Artio's `messageType` long.
    private static final long MSG_TYPE_APPL_MSG_REQ_ACK = 'B' | ('X' << 8);

    private final MdFixAcceptorBridge bridge;
    private final DepthCacheStore depthCacheStore;
    private final boolean incrementalEnabled;
    private final @Nullable Integer maxSubscriptionsPerSession;
    private final @Nullable Integer maxSymbolsPerRequest;
    private final int rejectBodyCapacity;

    /// `<session.id()>|<symbol>` → sentinel — per-session active
    /// subscription counter. Parallels the legacy QFJ acceptor's
    /// `activeSubscriptions` map; checked against
    /// [#maxSubscriptionsPerSession] on each subscribe.
    private final ConcurrentHashMap<String, Long> activeSubscriptions = new ConcurrentHashMap<>();
    /// T-0259: the venue's limit on subscriptions across all sessions; 0 = none.
    private volatile int maxSubscriptions;

    /// `Symbol` → `instrumentId` cache, populated on first successful
    /// resolution. The negative-result path returns `-1` and is not
    /// cached so that newly registered instruments become resolvable on
    /// the next subscribe.
    private final ConcurrentHashMap<String, Integer> symbolToInstrument = new ConcurrentHashMap<>();

    private final MdArtioFixFramer rejectFramer;
    private final byte[] rejectBodyBuffer;

    /// Creates the adapter.
    ///
    /// @param bridgeArg                       the F-038 acceptor bridge
    /// @param depthCacheStoreArg              symbol → instrumentId source
    /// @param incrementalEnabledArg           when `false`, every
    ///                                        `MDUpdateType=1` subscribe is
    ///                                        rejected
    /// @param maxSubscriptionsPerSessionArg   per-session subscription cap;
    ///                                        `null` means unlimited
    /// @param maxSymbolsPerRequestArg         per-request `NoRelatedSym`
    ///                                        cap; `null` means unlimited
    public MdArtioRequestAdapter(
            final MdFixAcceptorBridge bridgeArg,
            final DepthCacheStore depthCacheStoreArg,
            final boolean incrementalEnabledArg,
            final @Nullable Integer maxSubscriptionsPerSessionArg,
            final @Nullable Integer maxSymbolsPerRequestArg) {
        this.bridge = Objects.requireNonNull(bridgeArg, "bridge");
        this.depthCacheStore = Objects.requireNonNull(depthCacheStoreArg, "depthCacheStore");
        this.incrementalEnabled = incrementalEnabledArg;
        this.maxSubscriptionsPerSession = maxSubscriptionsPerSessionArg;
        this.maxSymbolsPerRequest = maxSymbolsPerRequestArg;
        this.rejectBodyCapacity = 256;
        this.rejectBodyBuffer = new byte[rejectBodyCapacity];
        this.rejectFramer = new MdArtioFixFramer(512);
    }

    @Override
    public boolean onSubscribe(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final boolean incremental, final int noRelatedSym) {
        // No entry-type list supplied: the book, as every request before T-0216 was served.
        return onSubscribe(session, symbolAscii, symbolLength, mdReqIdAscii, mdReqIdLength,
                incremental, noRelatedSym, MdRequestedEntryTypes.BOOK);
    }

    @Override
    public boolean onSubscribe(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final boolean incremental, final int noRelatedSym,
                                final int entryTypes) {
        final String symbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
        return onSubscribeAll(session, new String[] {symbol}, mdReqIdAscii, mdReqIdLength,
                incremental, noRelatedSym, entryTypes);
    }

    /// Serves a subscribe request for every symbol it names, or rejects it whole (T-0231): if
    /// any check fails, one `MarketDataRequestReject` is sent and no symbol of the request is
    /// subscribed. A symbol named twice is subscribed once.
    @Override
    public boolean onSubscribeAll(final Session session, final String[] requested,
                                  final byte[] mdReqIdAscii, final int mdReqIdLength,
                                  final boolean incremental, final int noRelatedSym,
                                  final int entryTypes) {
        Objects.requireNonNull(session, "session");
        final byte[] mdReqIdCopy = copyOf(mdReqIdAscii, mdReqIdLength);
        final LinkedHashSet<String> symbols = new LinkedHashSet<>(Arrays.asList(requested));
        if (!admits(session, mdReqIdCopy, symbols, Math.max(noRelatedSym, requested.length), incremental)) {
            return false;
        }
        final int[] instrumentIds = resolveAll(session, mdReqIdCopy, symbols);
        if (instrumentIds == null
                || !servesAsAsked(session, mdReqIdCopy, symbols, incremental, entryTypes)
                || !withinSubscriptionLimits(session, mdReqIdCopy, symbols)
                || !subscribeEach(session, mdReqIdCopy, symbols, instrumentIds, incremental, entryTypes)) {
            return false;
        }
        LOG.info("MD subscribe: session={} symbols={} incremental={}", session.id(), symbols, incremental);
        return true;
    }

    /// The request's own limits: the symbols it names, and the incremental feed being on.
    private boolean admits(final Session session, final byte[] mdReqId, final Set<String> symbols,
                           final int named, final boolean incremental) {
        if (maxSymbolsPerRequest != null && named > maxSymbolsPerRequest) {
            LOG.info("MD subscribe rejected (symbols per request): session={} count={} limit={}",
                    session.id(), named, maxSymbolsPerRequest);
            sendRequestReject(session, mdReqId, REJ_LIMIT_EXCEEDED, "Too many symbols in request");
            return false;
        }
        if (incremental && !incrementalEnabled) {
            LOG.info("MD subscribe rejected (incremental disabled): session={} symbols={}",
                    session.id(), symbols);
            sendRequestReject(session, mdReqId, REJ_UNSUPPORTED_MD_UPDATE_TYPE,
                    FeatureRejectText.forValue(MarketDataFeature.INCREMENTAL));
            return false;
        }
        return true;
    }

    /// Each symbol's instrument, in the request's order, or `null` (with the reject sent) when one
    /// is unknown.
    private int @Nullable [] resolveAll(final Session session, final byte[] mdReqId,
                                        final Set<String> symbols) {
        final int[] instrumentIds = new int[symbols.size()];
        int n = 0;
        for (final String symbol : symbols) {
            final int instrumentId = resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                LOG.info("MD subscribe rejected (unknown symbol): session={} symbol={}",
                        session.id(), symbol);
                sendRequestReject(session, mdReqId,
                        REJ_UNKNOWN_SYMBOL, "Unknown symbol: " + symbol);
                return null;
            }
            instrumentIds[n++] = instrumentId;
        }
        return instrumentIds;
    }

    /// T-0216: the venue's market-data profile decides whether the request can be served as asked.
    /// A mock or partially wired bridge has no profile; the defaults then apply.
    private boolean servesAsAsked(final Session session, final byte[] mdReqId, final Set<String> symbols,
                                  final boolean incremental, final int entryTypes) {
        final MarketDataProfile wired = bridge.profile();
        final MarketDataProfile profile = wired != null ? wired : MarketDataProfile.defaults();
        if (!MdRequestedEntryTypes.acceptable(profile.entryTypePolicy(), entryTypes)) {
            LOG.info("MD subscribe rejected (entry types): session={} symbols={} entryTypes={}",
                    session.id(), symbols, entryTypes);
            sendRequestReject(session, mdReqId, REJ_UNSUPPORTED_MD_ENTRY_TYPE,
                    "Unsupported MDEntryType: this venue publishes 0 (Bid), 1 (Offer) and 2 (Trade)");
            return false;
        }
        // T-0259: what is offered depends on the session's own conflation setting.
        final boolean conflated = wired != null
                ? bridge.conflationNanosFor(session) > 0L : profile.conflationIntervalNanos() > 0L;
        if (profile.updateTypeMismatch() == MarketDataProfile.UpdateTypeMismatch.REJECT
                && !profile.offers(incremental, conflated)) {
            LOG.info("MD subscribe rejected (update type not offered): session={} symbols={} incremental={}",
                    session.id(), symbols, incremental);
            sendRequestReject(session, mdReqId, REJ_UNSUPPORTED_MD_UPDATE_TYPE, updateTypeNotOffered(incremental));
            return false;
        }
        return true;
    }

    /// The reject text for an `MDUpdateType` the venue does not publish.
    ///
    /// @param incremental whether the request asked for incremental refreshes
    /// @return the text
    static String updateTypeNotOffered(final boolean incremental) {
        return incremental
                ? "Unsupported MDUpdateType: this venue publishes full refreshes only"
                : "Unsupported MDUpdateType: this venue publishes incremental refreshes only";
    }

    /// The session's limit, then (T-0259) the venue-wide one: each counts what the request would
    /// add, and a request that would pass either is refused whole.
    private boolean withinSubscriptionLimits(final Session session, final byte[] mdReqId,
                                             final Set<String> symbols) {
        int added = 0;
        for (final String symbol : symbols) {
            if (!activeSubscriptions.containsKey(subscriptionKey(session, symbol))) {
                added++;
            }
        }
        if (added == 0) {
            return true;
        }
        if (maxSubscriptionsPerSession != null
                && countSubscriptionsForSession(session.id()) + added > maxSubscriptionsPerSession) {
            LOG.info("MD subscribe rejected (session limit): session={} symbols={} limit={}",
                    session.id(), symbols, maxSubscriptionsPerSession);
            sendRequestReject(session, mdReqId, REJ_LIMIT_EXCEEDED, "Subscription limit exceeded");
            return false;
        }
        final int venueLimit = maxSubscriptions;
        if (venueLimit > 0 && activeSubscriptions.size() + added > venueLimit) {
            LOG.info("MD subscribe rejected (venue limit): session={} symbols={} limit={}",
                    session.id(), symbols, venueLimit);
            sendRequestReject(session, mdReqId, REJ_LIMIT_EXCEEDED, "Venue subscription limit exceeded");
            return false;
        }
        return true;
    }

    /// Subscribes each symbol through the bridge; on a refusal, undoes what this request added and
    /// rejects it.
    private boolean subscribeEach(final Session session, final byte[] mdReqId, final Set<String> symbols,
                                  final int[] instrumentIds, final boolean incremental, final int entryTypes) {
        final List<String> newlySubscribed = new ArrayList<>(symbols.size());
        int n = 0;
        for (final String symbol : symbols) {
            final int instrumentId = instrumentIds[n++];
            symbolToInstrument.put(symbol, instrumentId);
            if (!bridge.onSubscribeArtio(session, instrumentId, mdReqId, incremental, entryTypes)) {
                // Nothing of a rejected request stays subscribed: undo what this request added.
                for (final String done : newlySubscribed) {
                    bridge.onUnsubscribeArtio(session, symbolToInstrument.getOrDefault(done, -1));
                    activeSubscriptions.remove(subscriptionKey(session, done));
                }
                LOG.info("MD subscribe rejected (no dialect binding): session={} symbol={}",
                        session.id(), symbol);
                sendRequestReject(session, mdReqId, REJ_NO_REASON, "Dialect binding not resolved");
                return false;
            }
            if (activeSubscriptions.put(subscriptionKey(session, symbol), session.id()) == null) {
                newlySubscribed.add(symbol);
            }
        }
        return true;
    }

    /// T-0259 — sets the venue's limit on market-data subscriptions across all sessions
    /// (`market.market-data.max-subscriptions`). A request that would take the venue past it is
    /// refused with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=4`.
    ///
    /// @param limit the limit; 0 for none
    public void setMaxSubscriptions(final int limit) {
        this.maxSubscriptions = Math.max(0, limit);
    }

    /// T-0259 — the number of market-data subscriptions across all sessions.
    ///
    /// @return the count
    public int subscriptionCount() {
        return activeSubscriptions.size();
    }

    @Override
    public void onUnservableRequest(final Session session,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final boolean tooManySymbols, final String text) {
        Objects.requireNonNull(session, "session");
        sendRequestReject(session, copyOf(mdReqIdAscii, mdReqIdLength),
                tooManySymbols ? REJ_LIMIT_EXCEEDED : REJ_NO_REASON, text);
    }

    /// Feature 041 RD-4: refuses a request whose `SecurityID` cannot be resolved, with
    /// `MDReqRejReason=0` (unknown symbol) for an unknown or mismatched instrument and with no
    /// reason for a malformed pair; `Text (58)` says which.
    @Override
    public void onInstrumentRefused(final Session session,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final boolean unknownInstrument, final String text) {
        Objects.requireNonNull(session, "session");
        sendRequestReject(session, copyOf(mdReqIdAscii, mdReqIdLength),
                unknownInstrument ? REJ_UNKNOWN_SYMBOL : REJ_NO_REASON, text);
    }

    @Override
    public void onUnsubscribe(final Session session,
                              final byte[] symbolAscii, final int symbolLength,
                              final byte[] mdReqIdAscii, final int mdReqIdLength) {
        Objects.requireNonNull(session, "session");
        final String symbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
        final int instrumentId = symbolToInstrument.getOrDefault(symbol, -1);
        if (instrumentId >= 0) {
            bridge.onUnsubscribeArtio(session, instrumentId);
        }
        activeSubscriptions.remove(subscriptionKey(session, symbol));
        LOG.info("MD unsubscribe: session={} symbol={}", session.id(), symbol);
    }

    @Override
    public void onReplayRequest(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final long fromSeq, final long toSeq) {
        Objects.requireNonNull(session, "session");
        final String symbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
        final int instrumentId = symbolToInstrument.getOrDefault(symbol, -1);
        if (instrumentId < 0) {
            LOG.info("MD replay rejected (unknown/unsubscribed symbol): session={} symbol={}",
                    session.id(), symbol);
            sendRequestReject(session, copyOf(mdReqIdAscii, mdReqIdLength),
                    REJ_UNKNOWN_SYMBOL, "Unknown symbol: " + symbol);
            return;
        }
        final boolean queued = bridge.onReplayRequestArtio(session, instrumentId, fromSeq, toSeq);
        LOG.info("MD replay request: session={} symbol={} range=[{}, {}] queued={}",
                session.id(), symbol, fromSeq, toSeq, queued);
    }

    @Override
    public void onApplicationMessageRequest(final Session session,
                                            final byte[] symbolAscii, final int symbolLength,
                                            final byte[] applReqIdAscii, final int applReqIdLength,
                                            final long fromSeq, final long toSeq) {
        Objects.requireNonNull(session, "session");
        // T-0175: the FIX 5.0 35=BW carrier (FIXT.1.1 sessions). Resolve the
        // instrument and queue the same carrier-agnostic replay as the 35=V
        // path, then acknowledge with a 35=BX ApplicationMessageRequestAck:
        // ApplResponseType=0 (proceeding) when the retained 35=X re-stream
        // follows, =2 (no data) when there is nothing to replay.
        final byte[] applReqId = copyOf(applReqIdAscii, applReqIdLength);
        // T-0177: the instrument rides as RefApplID (the application-stream id).
        final byte[] refApplId = copyOf(symbolAscii, symbolLength);
        final String symbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
        final int instrumentId = symbolToInstrument.getOrDefault(symbol, -1);
        if (instrumentId < 0 || fromSeq < 1L || toSeq < fromSeq) {
            LOG.info("MD 35=BW replay rejected (unknown symbol / bad range): session={} symbol={} range=[{}, {}]",
                    session.id(), symbol, fromSeq, toSeq);
            sendApplicationMessageRequestAck(session, applReqId, refApplId, fromSeq, toSeq,
                    Fix50Sp2StandardPlugin.APPL_RESPONSE_TYPE_NO_DATA);
            return;
        }
        // Send the 35=BX ack BEFORE queuing the replay: the ack is framed on this
        // (library poll) thread and its sequence number is assigned here, while
        // the replayed 35=X are sent on the MD dispatch/writer thread. Queuing
        // wakes that thread, so emitting the ack first — then offering to the
        // replay queue (which establishes happens-before for the drain) — keeps
        // the session's outbound sequence monotonic (35=BX < replayed 35=X) and
        // avoids a cross-thread MsgSeqNum race.
        sendApplicationMessageRequestAck(session, applReqId, refApplId, fromSeq, toSeq,
                Fix50Sp2StandardPlugin.APPL_RESPONSE_TYPE_REQUEST_PROCEEDING);
        final boolean queued = bridge.onReplayRequestArtio(session, instrumentId, fromSeq, toSeq);
        LOG.info("MD 35=BW replay request: session={} symbol={} range=[{}, {}] queued={}",
                session.id(), symbol, fromSeq, toSeq, queued);
    }

    /// T-0175 / T-0177 — frames + sends a FIX 5.0 SP2 `35=BX
    /// ApplicationMessageRequestAck` (FIXT.1.1 / `1128=9`) acknowledging a `35=BW`
    /// request. The body is encoded by
    /// [Fix50Sp2StandardPlugin#encodeApplicationMessageRequestAck] (the 5.0-only
    /// message lives on the 5.0 plugin), echoing the requested `RefApplID` +
    /// range in the `NoApplIDs` group; this framer adds the FIXT.1.1 session
    /// header and serialises through [SessionOutboundWriter].
    private void sendApplicationMessageRequestAck(final Session session, final byte[] applReqId,
                                                  final byte[] refApplId,
                                                  final long fromSeq, final long toSeq,
                                                  final int applResponseType) {
        if (!session.isActive()) {
            return;
        }
        final int bodyLen = Fix50Sp2StandardPlugin.encodeApplicationMessageRequestAck(
                applReqId, 0, applReqId.length, refApplId, 0, refApplId.length,
                fromSeq, toSeq, applResponseType, rejectBodyBuffer, 0);
        final byte[] senderCompIdBytes = session.compositeKey().localCompId()
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] targetCompIdBytes = session.compositeKey().remoteCompId()
                .getBytes(StandardCharsets.US_ASCII);
        // T-0259: the sequence number is taken under the publication lock, with the send: the
        // market-data writer thread sends on this session too.
        final long position = SessionOutboundWriter.sendNextInSequence(session,
                new RejectFrame(seqNum -> rejectFramer.frame(
                        rejectBodyBuffer, 0, bodyLen,
                        rejectBodyBuffer, 0, 0, /*spliceOffset=*/ -1,
                        senderCompIdBytes, 0, senderCompIdBytes.length,
                        targetCompIdBytes, 0, targetCompIdBytes.length,
                        BEGIN_STRING_FIXT11, APPL_VER_ID_FIX50SP2, 0, APPL_VER_ID_FIX50SP2.length,
                        seqNum, RealTime.millis())),
                MSG_TYPE_APPL_MSG_REQ_ACK);
        if (position < 0L) {
            LOG.warn("MD 35=BX ack trySend failed (position={}{}): session={}",
                    position, backPressureNote(position), session.id());
        }
    }

    @Override
    public void onSessionDisconnect(final Session session) {
        Objects.requireNonNull(session, "session");
        bridge.onSessionDisconnectArtio(session);
        final String prefix = sessionKeyPrefix(session);
        activeSubscriptions.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /// Test-only inspection — number of currently tracked subscriptions
    /// across all sessions.
    int activeSubscriptionCount() {
        return activeSubscriptions.size();
    }

    /// Resolves a symbol to an instrumentId through the [DepthCacheStore]'s symbol index, whatever
    /// the id (T-0341: it used to scan ids 0 to 999 only). Returns `-1` if no entry matches.
    private int resolveInstrumentId(final String symbol) {
        return depthCacheStore.instrumentIdOf(symbol);
    }

    private int countSubscriptionsForSession(final long sessionId) {
        int n = 0;
        for (final long id : activeSubscriptions.values()) {
            if (id == sessionId) {
                n++;
            }
        }
        return n;
    }

    private static String subscriptionKey(final Session session, final String symbol) {
        return sessionKeyPrefix(session) + symbol;
    }

    private static String sessionKeyPrefix(final Session session) {
        return Long.toString(session.id()) + '|';
    }

    private static byte[] copyOf(final byte[] src, final int length) {
        final byte[] dst = new byte[length];
        System.arraycopy(src, 0, dst, 0, length);
        return dst;
    }

    /// Emits a `35=Y MarketDataRequestReject` body via [MdArtioFixFramer]
    /// and `Session.trySend`. Reject body shape:
    /// `35=Y<SOH>262=<mdReqId><SOH>281=<reason><SOH>58=<text><SOH>`.
    /// The framer prepends the session header (8/9/34/49/52/56) and
    /// appends the `10=` trailer.
    private void sendRequestReject(final Session session, final byte[] mdReqId,
                                    final char reasonCode, final String reasonText) {
        final int bodyLen = buildRejectBody(mdReqId, reasonCode, reasonText);
        if (bodyLen < 0) {
            LOG.warn("MD reject body too large to frame: session={} mdReqId={}",
                    session.id(), new String(mdReqId, StandardCharsets.US_ASCII));
            return;
        }
        if (!session.isActive()) {
            LOG.debug("MD reject skipped (session not active): session={}", session.id());
            return;
        }
        // T-0126 tuning tip 2: framer now takes byte[]/int/int CompID triples.
        // This is the reject path (cold; allocation here is acceptable —
        // the hot per-snapshot path uses the cached SubscriberSnapshot bytes).
        final byte[] senderCompIdBytes = session.compositeKey().localCompId()
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] targetCompIdBytes = session.compositeKey().remoteCompId()
                .getBytes(StandardCharsets.US_ASCII);
        // T-0152: all sends serialize through SessionOutboundWriter. T-0259: the sequence number
        // is taken under the same lock, with the send: the market-data writer thread sends on this
        // session too, and a number read before the lock could be taken by it as well.
        final long position = SessionOutboundWriter.sendNextInSequence(session,
                new RejectFrame(seqNum -> rejectFramer.frame(
                        rejectBodyBuffer, 0, bodyLen,
                        mdReqId, 0, mdReqId.length, /*spliceOffset=*/ -1,
                        senderCompIdBytes, 0, senderCompIdBytes.length,
                        targetCompIdBytes, 0, targetCompIdBytes.length,
                        seqNum, RealTime.millis())),
                /*messageType=*/ (long) 'Y');
        if (position < 0L) {
            LOG.warn("MD reject trySend failed (position={}{}): session={}",
                    position, backPressureNote(position), session.id());
        }
    }

    /// What a failed send's log line adds for a back-pressured publication.
    ///
    /// @param position the failed send's position
    /// @return `", back-pressured"` for back pressure or an admin action, else empty
    static String backPressureNote(final long position) {
        return position == Publication.BACK_PRESSURED || position == Publication.ADMIN_ACTION
                ? ", back-pressured" : "";
    }

    /// Constructs the reject body bytes in [#rejectBodyBuffer]. Returns
    /// the body length, or `-1` if the body would overflow.
    /// Builds the `35=Y` body: `262`, then `281` unless `reasonCode` is [#REJ_NO_REASON], then
    /// `58`. The reason is always one FIX 4.4 character.
    private int buildRejectBody(final byte[] mdReqId, final char reasonCode, final String reasonText) {
        final boolean withReason = reasonCode != REJ_NO_REASON;
        if (withReason && !MdRejectReasonValues.isFix44Value(reasonCode)) {
            throw new IllegalArgumentException("Not a FIX 4.4 MDReqRejReason: " + reasonCode);
        }
        final byte[] textBytes = reasonText.getBytes(StandardCharsets.US_ASCII);
        final int total = MSG_TYPE_REJECT.length + 1
                + TAG_262.length + mdReqId.length + 1
                + (withReason ? TAG_281.length + 2 : 0)
                + TAG_58.length + textBytes.length + 1;
        if (total > rejectBodyCapacity) {
            return -1;
        }
        int pos = 0;
        System.arraycopy(MSG_TYPE_REJECT, 0, rejectBodyBuffer, pos, MSG_TYPE_REJECT.length);
        pos += MSG_TYPE_REJECT.length;
        rejectBodyBuffer[pos++] = SOH;
        System.arraycopy(TAG_262, 0, rejectBodyBuffer, pos, TAG_262.length);
        pos += TAG_262.length;
        System.arraycopy(mdReqId, 0, rejectBodyBuffer, pos, mdReqId.length);
        pos += mdReqId.length;
        rejectBodyBuffer[pos++] = SOH;
        if (withReason) {
            System.arraycopy(TAG_281, 0, rejectBodyBuffer, pos, TAG_281.length);
            pos += TAG_281.length;
            rejectBodyBuffer[pos++] = (byte) reasonCode;
            rejectBodyBuffer[pos++] = SOH;
        }
        System.arraycopy(TAG_58, 0, rejectBodyBuffer, pos, TAG_58.length);
        pos += TAG_58.length;
        System.arraycopy(textBytes, 0, rejectBodyBuffer, pos, textBytes.length);
        pos += textBytes.length;
        rejectBodyBuffer[pos++] = SOH;
        return pos;
    }

    /// A reply framed by [#rejectFramer] once its sequence number is known (T-0259).
    private final class RejectFrame implements SessionOutboundWriter.SequencedFrame {
        private final IntConsumer framing;

        RejectFrame(final IntConsumer framingArg) {
            this.framing = framingArg;
        }

        @Override
        public void frame(final int seqNum) {
            framing.accept(seqNum);
        }

        @Override
        public DirectBuffer buffer() {
            return rejectFramer.buffer();
        }

        @Override
        public int offset() {
            return rejectFramer.frameOffset();
        }

        @Override
        public int length() {
            return rejectFramer.frameLength();
        }
    }
}
