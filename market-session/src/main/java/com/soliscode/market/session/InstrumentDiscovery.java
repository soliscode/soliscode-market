package com.soliscode.market.session;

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

    private final InstrumentService instrumentService;
    private final AtomicLong responseIds = new AtomicLong();

    /// Creates the discovery service.
    ///
    /// @param instrumentServiceArg the venue's instruments
    public InstrumentDiscovery(final InstrumentService instrumentServiceArg) {
        this.instrumentService = instrumentServiceArg;
    }

    /// The `SecurityList` answering a request: every instrument (type 4), or the one it names
    /// (type 0, by Symbol or SecurityID); [#RESULT_NONE_FOUND] when nothing matches and
    /// [#RESULT_UNSUPPORTED] for other request types.
    ///
    /// @param request the decoded `SecurityListRequest`
    /// @return the answer, ready to send
    public SecurityListEncoder securityList(final SecurityListRequestDecoder request) {
        SecurityListEncoder list = new SecurityListEncoder();
        list.securityReqID(request.securityReqIDAsString());
        list.securityResponseID(nextResponseId());
        List<Instrument> instruments;
        int type = request.securityListRequestType();
        if (type == LIST_ALL) {
            instruments = sorted(instrumentService.allInstruments());
        } else if (type == LIST_BY_INSTRUMENT) {
            Instrument one = named(request);
            instruments = one != null ? List.of(one) : List.of();
        } else {
            list.securityRequestResult(RESULT_UNSUPPORTED);
            return list;
        }
        if (instruments.isEmpty()) {
            list.securityRequestResult(RESULT_NONE_FOUND);
            return list;
        }
        list.securityRequestResult(RESULT_VALID);
        list.totNoRelatedSym(instruments.size());
        list.lastFragment(true);
        FixInstrumentFields fields = new FixInstrumentFields();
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
            if (byId == null || (request.hasSymbol() && byId != bySymbol)) {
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
