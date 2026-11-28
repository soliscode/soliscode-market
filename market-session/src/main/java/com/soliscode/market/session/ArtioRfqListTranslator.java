/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.session.ArtioFixDecoders.QuoteRequestAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.RequestLine;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;

/// T-0355 (RQ-21): translates a `QuoteRequest (35=R)` that is an RFQ list, NoRelatedSym 2 or more
/// (Feature 011 design "Lists", api-contracts "RFQ over FIX 4.4", "Lists"). Part of
/// [ArtioFixTranslator], whose RFQ id store, roles, instrument lookup and checks it uses.
///
/// Every check is made before any answer, in the design's order:
/// 1. the request as a whole: the session's role, NoRelatedSym against the entries read, the most
///    lines, an instrument on two lines, a QuoteReqID used already; each refuses the request with one
///    QuoteRequestReject naming every line;
/// 2. each line's own checks, as [ArtioFixTranslator#translateQuoteRequest] makes a single request's,
///    collected without sending. Under `reject-mode: WHOLE_LIST` the first line refused refuses the
///    list ("Line *k*: " and its Text). Under `INVALID_LINES` a list with no line valid gets one
///    QuoteRequestReject a line and reserves nothing;
/// 3. the throttle step, once; then the ids are reserved ([RfqIds#openList]) and one command carries
///    the valid lines. The line refusals are held until the acceptor has sent the command
///    ([#sendLineRefusals]); if it could not, they are dropped ([#dropLineRefusals]) and the
///    request's answer is the acceptor's "venue busy".
///
/// Thread safety: single-threaded, like the translator.
final class ArtioRfqListTranslator {

    /// QuoteRequestRejectReason (658) values.
    static final int QRR_UNKNOWN_SYMBOL = 1;
    static final int QRR_EXCEEDS_LIMIT = 3;
    static final int QRR_TOO_LATE = 4;
    static final int QRR_NOT_AUTHORIZED = 6;
    static final int QRR_NO_MARKET = 8;
    static final int QRR_OTHER = 99;

    private static final int FIX_SIDE_BUY = OeCodes.SIDE_BUY;
    private static final int FIX_SIDE_SELL = OeCodes.SIDE_SELL;
    private static final int[] NO_NAMED_DEALERS = new int[0];

    private final ArtioFixTranslator translator;
    private int maxLines = 50;
    private boolean rejectWholeList;
    private boolean wholeListInvitation;
    /// The line refusals of the last list translated, held until its command is sent.
    private final List<LineRefusal> pending = new ArrayList<>();
    private String pendingQuoteReqId = "";

    /// A line refused, to be answered with a QuoteRequestReject naming it.
    ///
    /// @param symbol the line's symbol, as sent or resolved, or `[N/A]`
    /// @param reason the QuoteRequestRejectReason
    /// @param text the reason in words
    private record LineRefusal(String symbol, int reason, String text) { }

    /// Creates the list translator part of `translatorArg`.
    ///
    /// @param translatorArg the order-entry translator
    ArtioRfqListTranslator(final ArtioFixTranslator translatorArg) {
        this.translator = translatorArg;
    }

    /// Sets the list settings (`market.rfq.list.*`).
    ///
    /// @param maxLinesArg the most lines a list may have, 1 or more
    /// @param rejectWholeListArg whether a refused line refuses the list (`reject-mode: WHOLE_LIST`)
    /// @param wholeListInvitationArg whether dealers are invited with one QuoteRequest for the list
    void settings(final int maxLinesArg, final boolean rejectWholeListArg, final boolean wholeListInvitationArg) {
        this.maxLines = Math.max(1, maxLinesArg);
        this.rejectWholeList = rejectWholeListArg;
        this.wholeListInvitation = wholeListInvitationArg;
    }

    /// Translates a list.
    ///
    /// @param a the request as read
    /// @param sessionId the requester's session
    /// @param firmId its firm, 0 for none
    /// @param senderCompId its CompID
    /// @param rateLimitCtx its rate-limit state, or `null`
    /// @param rejectCallback where refusals are sent
    /// @return the command, or `null` when the request was answered here (refused or throttled)
    @Nullable RfqCommand translate(final QuoteRequestAcceptor a, final int sessionId, final int firmId,
                                   final String senderCompId, final @Nullable SessionRateLimitContext rateLimitCtx,
                                   final ArtioFixTranslator.RejectionCallback rejectCallback) {
        pending.clear();
        String quoteReqId = a.quoteReqId();
        pendingQuoteReqId = quoteReqId;
        int read = a.linesRead;
        int count = Math.min(a.declaredLines, read);
        // Sized by the entries read, which the message's length bounds, never by the NoRelatedSym sent.
        List<String> sent = new ArrayList<>(read);
        for (int i = 0; i < read; i++) {
            sent.add(sentSymbol(a.line(i)));
        }

        // 1. The request as a whole.
        if (listRefused(a, sessionId, count, sent, rejectCallback)) {
            return null;
        }
        int[] instruments = new int[count];
        String[] instrumentRefusals = new String[count];
        if (!linesResolved(a, count, instruments, instrumentRefusals, sent, rejectCallback)) {
            return null;
        }
        RfqIds ids = translator.rfqIds();
        if (ids.isQuoteReqIdUsed(sessionId, quoteReqId)) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, QRR_OTHER, "Duplicate QuoteReqID: " + quoteReqId);
            return null;
        }
        LineRefusal dealersRefusal = namedDealersRefusal(a, count);
        if (dealersRefusal != null) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, dealersRefusal.reason(), dealersRefusal.text());
            return null;
        }

        // 2. Each line's own checks, collected.
        @Nullable LineRefusal[] refusals = new @Nullable LineRefusal[count];
        long[] expiries = new long[count];
        int valid = lineRefusals(a, count, instruments, instrumentRefusals, sent, sessionId, firmId, refusals,
                expiries, rejectCallback);
        if (valid <= 0) {
            return null;
        }

        // 3. The throttle, the ids, the command.
        if (translator.throttled("R", rateLimitCtx)) {
            return null; // throttled (Feature 027): its reply is the session layer's
        }
        int[] lineSides = new int[valid];
        RfqIds.RfqList list = openList(a, sessionId, senderCompId, count, instruments, refusals, lineSides);
        if (list == null) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, QRR_OTHER, "Duplicate QuoteReqID: " + quoteReqId);
            return null;
        }
        return listCommand(a, sessionId, firmId, list, count, instruments, lineSides, refusals, expiries);
    }

    /// Opens the list of its valid lines in the RFQ id store, their sides into `lineSides`.
    ///
    /// @return the list, or `null` when its QuoteReqID was taken meanwhile
    private RfqIds.@Nullable RfqList openList(final QuoteRequestAcceptor a, final int sessionId,
                                              final String senderCompId, final int count, final int[] instruments,
                                              final @Nullable LineRefusal[] refusals, final int[] lineSides) {
        int[] lineInstruments = new int[lineSides.length];
        int n = 0;
        for (int i = 0; i < count; i++) {
            if (refusals[i] == null) {
                lineInstruments[n] = instruments[i];
                lineSides[n] = domainSide(a.line(i));
                n++;
            }
        }
        return translator.rfqIds().openList(sessionId, a.quoteReqId(), senderCompId, wholeListInvitation,
                lineInstruments, lineSides);
    }

    /// The request as a whole: the session may request, its NoRelatedSym is what was read, and the list
    /// is no longer than the venue allows.
    ///
    /// @return `true` when the list was refused
    private boolean listRefused(final QuoteRequestAcceptor a, final int sessionId, final int count,
                                final List<String> sent, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteReqId = a.quoteReqId();
        int declared = a.declaredLines;
        int read = a.linesRead;
        if (!translator.rfqRole(sessionId).mayRequest()) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, QRR_NOT_AUTHORIZED,
                    "Session may not request quotes (its RFQ role is DEALER)");
            return true;
        }
        if (read != declared || a.strayFields > 0) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, QRR_OTHER, "NoRelatedSym (146) is " + declared
                    + " but " + read + " entries were read; each begins with Symbol (55)");
            return true;
        }
        if (count > maxLines) {
            rejectCallback.rejectQuoteList(quoteReqId, sent, QRR_EXCEEDS_LIMIT,
                    "List of " + count + " lines: the most is " + maxLines);
            return true;
        }
        return false;
    }

    /// Each line's instrument, into `instruments` (-1 with the reason in `instrumentRefusals` when not
    /// found), its symbol in `sent` when named by SecurityID alone; no instrument on two lines.
    ///
    /// @return `false` when the list was refused
    private boolean linesResolved(final QuoteRequestAcceptor a, final int count, final int[] instruments,
                                  final String[] instrumentRefusals, final List<String> sent,
                                  final ArtioFixTranslator.RejectionCallback rejectCallback) {
        for (int i = 0; i < count; i++) {
            RequestLine line = a.line(i);
            String symbol = line.symbol();
            instruments[i] = translator.resolveInstrument(!symbol.isEmpty(), symbol, line.securityId(),
                    line.securityIdSource());
            if (instruments[i] < 0) {
                instrumentRefusals[i] = translator.lastInstrumentRefusal();
                continue;
            }
            if (symbol.isEmpty()) {
                sent.set(i, translator.lastResolvedSymbol());
            }
            for (int j = 0; j < i; j++) {
                if (instruments[j] == instruments[i]) {
                    rejectCallback.rejectQuoteList(a.quoteReqId(), sent, QRR_OTHER, "Instrument " + sent.get(i)
                            + " is on lines " + (j + 1) + " and " + (i + 1));
                    return false;
                }
            }
        }
        return true;
    }

    /// Each line's refusal into `refusals` (`null` for a valid line), its expiry into `expiries`. A
    /// refused line refuses the list under `reject-mode: WHOLE_LIST`; a list with no valid line is
    /// answered line by line.
    ///
    /// @return the valid lines, or 0 when the list was answered here
    private int lineRefusals(final QuoteRequestAcceptor a, final int count, final int[] instruments,
                             final String[] instrumentRefusals, final List<String> sent, final int sessionId,
                             final int firmId, final @Nullable LineRefusal[] refusals, final long[] expiries,
                             final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteReqId = a.quoteReqId();
        int valid = 0;
        for (int i = 0; i < count; i++) {
            refusals[i] = lineRefusal(a.line(i), instruments[i], instrumentRefusals[i], sent.get(i), sessionId,
                    firmId, expiries, i);
            if (refusals[i] == null) {
                valid++;
            } else if (rejectWholeList) {
                LineRefusal r = refusals[i];
                rejectCallback.rejectQuoteList(quoteReqId, sent, r.reason(), "Line " + (i + 1) + ": " + r.text());
                return 0;
            }
        }
        if (valid == 0) {
            for (final LineRefusal r : refusals) {
                if (r != null) {
                    rejectCallback.rejectQuoteRequest(quoteReqId, r.symbol(), r.reason(), r.text());
                }
            }
        }
        return valid;
    }

    /// The command for a list that opened, its refused lines held to be sent after it ([#pending]).
    private RfqCommand listCommand(final QuoteRequestAcceptor a, final int sessionId, final int firmId,
                                   final RfqIds.RfqList list, final int count, final int[] instruments,
                                   final int[] lineSides, final @Nullable LineRefusal[] refusals,
                                   final long[] expiries) {
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(1)
                .sessionId(sessionId)
                .participantId(translator.rfqIds().participantId(translator.participant(sessionId)))
                .rfqId(list.listId())
                .firmId(firmId);
        int n = 0;
        for (int i = 0; i < count; i++) {
            LineRefusal r = refusals[i];
            if (r != null) {
                pending.add(r);
                continue;
            }
            RequestLine line = a.line(i);
            int named = line.parties.distinctNamed();
            cmd.addLine(list.lineRfqId(n), instruments[i], lineSides[n], line.orderQtySet ? line.orderQty : 0L,
                    expiries[i], line.requestQuoteType(), translator.accountIdOf(line.account()),
                    named > 0 ? line.parties.named() : NO_NAMED_DEALERS, i + 1);
            n++;
        }
        return cmd;
    }

    /// After a QuoteRequest's command has gone to the RFQ engine, or failed to: a list's line refusals
    /// are sent only once its command is sent; otherwise they are dropped, and the request's answer is
    /// the acceptor's "venue busy". Nothing for a single request.
    ///
    /// @param sent whether the engine's queue took the command
    /// @param rejectCallback where the line refusals go
    void afterDispatch(final boolean sent, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (sent) {
            sendLineRefusals(rejectCallback);
        } else {
            dropLineRefusals();
        }
    }

    /// Sends the line refusals held for the list just sent to the engine, then forgets them.
    ///
    /// @param rejectCallback where they are sent
    void sendLineRefusals(final ArtioFixTranslator.RejectionCallback rejectCallback) {
        for (final LineRefusal r : pending) {
            rejectCallback.rejectQuoteRequest(pendingQuoteReqId, r.symbol(), r.reason(), r.text());
        }
        pending.clear();
    }

    /// Forgets the line refusals held: the list was not sent, and its answer is the acceptor's.
    void dropLineRefusals() {
        pending.clear();
    }

    /// The line's refusal, as a single request's would be, or `null` when the line is valid; its
    /// ExpireTime, when valid, in `expiries[index]`.
    private @Nullable LineRefusal lineRefusal(final RequestLine line, final int instrumentId,
                                              final @Nullable String instrumentRefusal, final String symbol,
                                              final int sessionId, final int firmId, final long[] expiries,
                                              final int index) {
        if (line.inexact != null) {
            return new LineRefusal(symbol, QRR_EXCEEDS_LIMIT, line.inexact);
        }
        if (instrumentId < 0) {
            return new LineRefusal(symbol, QRR_UNKNOWN_SYMBOL,
                    instrumentRefusal != null ? instrumentRefusal : "Unknown symbol: " + symbol);
        }
        String rfqRejection = translator.rfqRequestRefusal(instrumentId, sessionId, firmId,
                translator.accountIdOf(line.account()));
        if (rfqRejection != null) {
            return new LineRefusal(symbol, ArtioFixTranslator.rfqRefusalReason(rfqRejection), rfqRejection);
        }
        LineRefusal expiryRefusal = lineExpiryRefusal(line, symbol, expiries, index);
        if (expiryRefusal != null) {
            return expiryRefusal;
        }
        if (line.requestQuoteType() < 0) {
            return new LineRefusal(symbol, QRR_OTHER,
                    "QuoteType (537) must be 0 (Indicative) or 1 (Tradeable): " + line.quoteType());
        }
        // The named firms' agreement and number were checked for the list ([#namedDealersRefusal]).
        String partiesProblem = line.parties.problem();
        if (partiesProblem != null) {
            return new LineRefusal(symbol, QRR_OTHER, partiesProblem);
        }
        return null;
    }

    /// T-0303 (Feature 011 Rule W-1): a line's ExpireTime, a UTC timestamp in the future, into
    /// `expiries[index]`; none when absent.
    ///
    /// @return the line's refusal, or `null`
    private @Nullable LineRefusal lineExpiryRefusal(final RequestLine line, final String symbol,
                                                    final long[] expiries, final int index) {
        String expireTime = line.expireTime();
        if (expireTime.isEmpty()) {
            return null;
        }
        long expireTimeMs = GtdExpiryTime.utcMillis(expireTime);
        if (expireTimeMs < 0) {
            return new LineRefusal(symbol, QRR_OTHER, "ExpireTime (126) is not a UTCTimestamp: " + expireTime);
        }
        if (expireTimeMs <= translator.venueMillis()) {
            return new LineRefusal(symbol, QRR_TOO_LATE, "ExpireTime (126) has passed");
        }
        expiries[index] = expireTimeMs;
        return null;
    }

    /// T-0379 (design "Lists", "Named dealers on a list"): a list names its dealers as a whole. The
    /// lines whose Parties are well formed must name the same dealer firms (in any order, each once),
    /// or none; and the venue's maximum is counted once for the list. A line with malformed Parties
    /// takes no part: it is an invalid line of its own.
    ///
    /// @param a the request as read
    /// @param count the lines
    /// @return the list's refusal (no symbol: it names every line), or `null`
    private @Nullable LineRefusal namedDealersRefusal(final QuoteRequestAcceptor a, final int count) {
        int first = -1;
        for (int i = 0; i < count; i++) {
            ArtioFixDecoders.PartiesReader parties = a.line(i).parties;
            parties.end();
            if (parties.problem() != null) {
                continue;
            }
            if (first < 0) {
                first = i;
            } else if (!parties.namesTheSameAs(a.line(first).parties)) {
                return new LineRefusal("", QRR_OTHER, "Lines " + (first + 1) + " and " + (i + 1)
                        + " name different dealers");
            }
        }
        if (first < 0) {
            return null;
        }
        int named = a.line(first).parties.distinctNamed();
        int maxNamed = translator.maxNamedDealers();
        if (named > maxNamed) {
            return new LineRefusal("", QRR_NO_MARKET,
                    "More dealers named (" + named + ") than the venue's maximum (" + maxNamed + ")");
        }
        return null;
    }

    /// T-0355: the line of a list a dealer's message names by the list's id and the Instrument.
    ///
    /// @param list the list
    /// @param instrument the message's Instrument
    /// @return the line's RFQ, or `null` when the instrument is on no line of the list (or unknown)
    RfqIds.@Nullable Rfq lineOf(final RfqIds.RfqList list, final RequestLine instrument) {
        String symbol = instrument.symbol();
        int instrumentId = translator.resolveInstrument(!symbol.isEmpty(), symbol, instrument.securityId(),
                instrument.securityIdSource());
        long lineId = instrumentId < 0 ? 0L : list.lineOn(instrumentId);
        return lineId == 0L ? null : translator.rfqIds().rfq(lineId);
    }

    /// T-0355: a line of the requester's list named by the line's own id (`R` and digits, the QuoteID of
    /// its acknowledgement), which the requester may pass on as it passes a single request by its
    /// QuoteReqID.
    ///
    /// @param list the list
    /// @param quoteId the QuoteID named
    /// @return the line's RFQ, or `null` when the id names no line of the list
    RfqIds.@Nullable Rfq lineNamed(final RfqIds.RfqList list, final String quoteId) {
        RfqIds.Rfq line = quoteId.isEmpty() ? null : translator.rfqIds().dealerRfq(quoteId);
        return line != null && line.listId() == list.listId() ? line : null;
    }

    /// T-0355: the refusal's Text for an instrument not on a list.
    ///
    /// @param list the list
    /// @param instrument the message's Instrument
    /// @return "Instrument *s* is not on list *L*"
    static String notOnList(final RfqIds.RfqList list, final RequestLine instrument) {
        String named = !instrument.symbol().isEmpty() ? instrument.symbol()
                : !instrument.securityId().isEmpty() ? instrument.securityId() : RfqIds.NO_SYMBOL;
        return "Instrument " + named + " is not on list " + RfqIds.venueListId(list.listId());
    }

    /// The QuoteRequestReject refusing a list as a whole: NoRelatedSym every line, each its symbol.
    ///
    /// @param quoteReqId the requester's QuoteReqID
    /// @param symbols each line's symbol, in line order
    /// @param reason the QuoteRequestRejectReason
    /// @param text the reason in words
    /// @return the message, to send
    static QuoteRequestRejectEncoder listReject(final String quoteReqId, final List<String> symbols,
                                                final int reason, final String text) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteRequestRejectReason(reason);
        int lines = Math.max(1, symbols.size());
        QuoteRequestRejectEncoder.RelatedSymGroupEncoder group = enc.relatedSymGroup(lines);
        for (int i = 0; i < lines; i++) {
            String symbol = i < symbols.size() ? symbols.get(i) : "";
            group.instrument().symbol(symbol.isEmpty() ? RfqIds.NO_SYMBOL : symbol);
            if (i + 1 < lines) {
                group = group.next();
            }
        }
        enc.text(text);
        return enc;
    }

    private static int domainSide(final RequestLine line) {
        int fixSide = line.sideSet ? line.side : 0;
        return fixSide == FIX_SIDE_BUY ? 0 : fixSide == FIX_SIDE_SELL ? 1 : 2;
    }

    /// The line's Symbol as sent, else `[N/A]` (resolved later where the line names a SecurityID).
    private static String sentSymbol(final RequestLine line) {
        String symbol = line.symbol();
        return symbol.isEmpty() ? RfqIds.NO_SYMBOL : symbol;
    }
}
