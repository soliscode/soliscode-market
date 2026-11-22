/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.session.artiogen.builder.InstrumentEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListEncoder;
import com.soliscode.market.session.artiogen.decoder.InstrumentDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;

import uk.co.real_logic.artio.CommonConfiguration;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Feature 041 RD-6 (T-0294): instrument discovery. Answers a `SecurityListRequest (35=x)` with a
/// `SecurityList (35=y)` and a `SecurityDefinitionRequest (35=c)` with a `SecurityDefinition
/// (35=d)`, on the order-entry and market-data ports alike.
///
/// Each instrument is reported with its Instrument component (Symbol and its reference data),
/// Currency, RoundLot (the lot size) and MinPriceIncrement (969, the tick, a FIX 5.0 field the
/// venue sends on FIX 4.4). The price precision follows from MinPriceIncrement: FIX prices are
/// decimal strings, and the venue holds 9 decimals (ADR 046).
///
/// Not on the order path: a request is rare, and each answer is built in new encoders.
public final class InstrumentDiscovery {

    /// SecurityListRequestType (559): the instrument the request names.
    static final int LIST_BY_INSTRUMENT = 0;
    /// SecurityListRequestType (559): every instrument.
    static final int LIST_ALL = 4;
    /// SecurityRequestResult (560): valid request.
    static final int RESULT_VALID = 0;
    /// SecurityRequestResult (560): invalid or unsupported request.
    static final int RESULT_UNSUPPORTED = 1;
    /// SecurityRequestResult (560): no instruments found that match the selection criteria.
    static final int RESULT_NONE_FOUND = 2;
    /// SecurityResponseType (323): accept the security proposal as is.
    static final int RESPONSE_ACCEPT = 1;
    /// SecurityResponseType (323): cannot match the selection criteria.
    static final int RESPONSE_NO_MATCH = 6;

    /// T-0343: the largest SecurityList message built, as encoded without the session's header
    /// fields. Artio encodes each sent message into a per-session buffer of
    /// [CommonConfiguration#DEFAULT_SESSION_BUFFER_SIZE] bytes unless `market.artio.engine.session-buffer-size`
    /// sets another (T-0355, which the order-entry discovery is given); the rest is left for the
    /// header the session adds (CompIDs, MsgSeqNum, SendingTime and so on).
    static final int DEFAULT_MAX_MESSAGE_BYTES = CommonConfiguration.DEFAULT_SESSION_BUFFER_SIZE - 2 * 1024;
    /// Room for NoRelatedSym (146) of a fragment, which the per-entry measure does not count.
    private static final int GROUP_COUNT_BYTES = 16;
    private static final String MEASURE_BEGIN_STRING = "FIX.4.4";
    private static final byte[] MEASURE_SENDING_TIME =
            "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);
    /// The buffer an answer is measured in: larger than any one message.
    private static final int SCRATCH_BYTES = 64 * 1024;

    private final InstrumentService instrumentService;
    private final int maxMessageBytes;
    private final AtomicLong responseIds = new AtomicLong();

    /// Creates the discovery service.
    ///
    /// @param instrumentServiceArg the venue's instruments
    public InstrumentDiscovery(final InstrumentService instrumentServiceArg) {
        this(instrumentServiceArg, DEFAULT_MAX_MESSAGE_BYTES);
    }

    /// Creates the discovery service with a given SecurityList fragment size: T-0355, the order-entry
    /// session's buffer (`market.artio.engine.session-buffer-size`) less room for the header.
    ///
    /// @param instrumentServiceArg the venue's instruments
    /// @param maxMessageBytesArg   the largest SecurityList message to build, header aside
    public InstrumentDiscovery(final InstrumentService instrumentServiceArg, final int maxMessageBytesArg) {
        this.instrumentService = instrumentServiceArg;
        this.maxMessageBytes = maxMessageBytesArg;
    }

    /// The `SecurityList` answering a request: every instrument (type 4), or the one it names
    /// (type 0, by Symbol or SecurityID); [#RESULT_NONE_FOUND] when nothing matches and
    /// [#RESULT_UNSUPPORTED] for other request types.
    ///
    /// T-0343: an answer too large for one message is split into fragments, each small enough
    /// for the session's encoding buffer. Every fragment carries the request's SecurityReqID, one
    /// SecurityResponseID, SecurityRequestResult and TotNoRelatedSym (393, the instruments in all
    /// the fragments); LastFragment (893) is `N` on each but the last, as FIX 4.4 gives them.
    ///
    /// @param request the decoded `SecurityListRequest`
    /// @return the answer's messages, in order, ready to send; at least one
    public List<SecurityListEncoder> securityList(final SecurityListRequestDecoder request) {
        String reqId = request.securityReqIDAsString();
        String responseId = nextResponseId();
        List<Instrument> instruments;
        int type = request.securityListRequestType();
        if (type == LIST_ALL) {
            instruments = sorted(instrumentService.allInstruments());
        } else if (type == LIST_BY_INSTRUMENT) {
            Instrument one = named(request);
            instruments = one != null ? List.of(one) : List.of();
        } else {
            return List.of(head(reqId, responseId).securityRequestResult(RESULT_UNSUPPORTED));
        }
        if (instruments.isEmpty()) {
            return List.of(head(reqId, responseId).securityRequestResult(RESULT_NONE_FOUND));
        }
        FixInstrumentFields fields = new FixInstrumentFields();
        MutableAsciiBuffer scratch = new MutableAsciiBuffer(new byte[SCRATCH_BYTES]);
        int fixed = encodedLength(fragment(reqId, responseId, instruments.size(), true, List.of(), fields), scratch);
        List<SecurityListEncoder> fragments = new ArrayList<>();
        List<Instrument> pending = new ArrayList<>();
        int pendingBytes = fixed + GROUP_COUNT_BYTES;
        for (final Instrument instrument : instruments) {
            int entryBytes = encodedLength(fragment(reqId, responseId, instruments.size(), true,
                    List.of(instrument), fields), scratch) - fixed;
            if (!pending.isEmpty() && pendingBytes + entryBytes > maxMessageBytes) {
                fragments.add(fragment(reqId, responseId, instruments.size(), false, pending, fields));
                pending = new ArrayList<>();
                pendingBytes = fixed + GROUP_COUNT_BYTES;
            }
            pending.add(instrument);
            pendingBytes += entryBytes;
        }
        fragments.add(fragment(reqId, responseId, instruments.size(), true, pending, fields));
        return fragments;
    }

    private static SecurityListEncoder head(final String reqId, final String responseId) {
        SecurityListEncoder list = new SecurityListEncoder();
        list.securityReqID(reqId);
        list.securityResponseID(responseId);
        return list;
    }

    private static SecurityListEncoder fragment(final String reqId, final String responseId, final int total,
            final boolean last, final List<Instrument> instruments, final FixInstrumentFields fields) {
        SecurityListEncoder list = head(reqId, responseId);
        list.securityRequestResult(RESULT_VALID);
        list.totNoRelatedSym(total);
        list.lastFragment(last);
        if (instruments.isEmpty()) {
            return list;
        }
        SecurityListEncoder.RelatedSymGroupEncoder entry = list.relatedSymGroup(instruments.size());
        for (int i = 0; i < instruments.size(); i++) {
            Instrument instrument = instruments.get(i);
            instrument(entry.instrument(), instrument, fields);
            if (instrument.reference().currency() != null) {
                entry.currency(instrument.reference().currency());
            }
            entry.roundLot(instrument.lotSize(), 0);
            entry.minPriceIncrement(PriceScale.mantissa(instrument.tickSize()),
                    PriceScale.exponent(instrument.tickSize()));
            if (i + 1 < instruments.size()) {
                entry = entry.next();
            }
        }
        return list;
    }

    /// The encoded length of a throwaway message, given a stand-in header so that codec validation,
    /// if enabled, finds its required fields; the same header in every measure, so it cancels out.
    private static int encodedLength(final SecurityListEncoder list, final MutableAsciiBuffer scratch) {
        list.header().beginString(MEASURE_BEGIN_STRING).senderCompID("S").targetCompID("T").msgSeqNum(1)
                .sendingTime(MEASURE_SENDING_TIME);
        return Encoder.length(list.encode(scratch, 0));
    }

    /// The `SecurityDefinition` answering a request for one instrument (by Symbol or SecurityID):
    /// [#RESPONSE_ACCEPT] with its fields, or [#RESPONSE_NO_MATCH] if the venue has no such
    /// instrument.
    ///
    /// @param request the decoded `SecurityDefinitionRequest`
    /// @return the answer, ready to send
    public SecurityDefinitionEncoder securityDefinition(final SecurityDefinitionRequestDecoder request) {
        SecurityDefinitionEncoder definition = new SecurityDefinitionEncoder();
        definition.securityReqID(request.securityReqIDAsString());
        definition.securityResponseID(nextResponseId());
        Instrument instrument = named(request);
        if (instrument == null) {
            definition.securityResponseType(RESPONSE_NO_MATCH);
            definition.text("Unknown instrument");
            return definition;
        }
        definition.securityResponseType(RESPONSE_ACCEPT);
        instrument(definition.instrument(), instrument, new FixInstrumentFields());
        if (instrument.reference().currency() != null) {
            definition.currency(instrument.reference().currency());
        }
        definition.roundLot(instrument.lotSize(), 0);
        definition.minPriceIncrement(PriceScale.mantissa(instrument.tickSize()),
                PriceScale.exponent(instrument.tickSize()));
        return definition;
    }

    /// The instrument a request's Instrument component names, by SecurityID and SecurityIDSource
    /// when both are given (and the Symbol, if also given, matches), else by Symbol.
    ///
    /// @param request the request's Instrument component
    /// @return the instrument, or `null`
    @Nullable Instrument named(final InstrumentDecoder request) {
        Instrument bySymbol = request.hasSymbol()
                ? instrumentService.findInstrumentBySymbol(text(request.symbol(), request.symbolLength()))
                        .orElse(null)
                : null;
        if (request.hasSecurityID() && request.hasSecurityIDSource()) {
            SecurityIdSource source = SecurityIdSource.fromFix(
                    text(request.securityIDSource(), request.securityIDSourceLength()));
            String id = text(request.securityID(), request.securityIDLength());
            Instrument byId = source == null ? null
                    : instrumentService.findInstrumentBySecurityId(source, id).orElse(null);
            if (byId == null || (request.hasSymbol() && !byId.equals(bySymbol))) {
                return null;
            }
            return byId;
        }
        return bySymbol;
    }

    private static String text(final char[] chars, final int length) {
        return new String(chars, 0, length);
    }

    private static void instrument(final InstrumentEncoder encoder, final Instrument instrument,
            final FixInstrumentFields fields) {
        encoder.symbol(instrument.symbol());
        fields.reference(encoder, instrument.reference());
    }

    private static List<Instrument> sorted(final Collection<Instrument> instruments) {
        List<Instrument> list = new ArrayList<>(instruments);
        list.sort(Comparator.comparingInt(Instrument::id));
        return list;
    }

    private String nextResponseId() {
        return Long.toString(responseIds.incrementAndGet());
    }
}
