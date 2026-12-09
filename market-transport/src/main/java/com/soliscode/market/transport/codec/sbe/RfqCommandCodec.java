/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqCommand` as the RFQ command log keeps it, with the
/// log's number and the venue time it was taken at (template 5).
///
/// ADR 065 (T-0310, schema version 19): an entry starts with [#MARKER] and the schema version, then
/// the block, every group (the named dealer firms, an RFQ list's lines with each line's named firms
/// and instrument terms, a single request's instrument terms, the dealer firms' facts, the firms a
/// restricted requester may ask, the start command's run settings), then the var-data: the client's
/// own id, the dealer's own QuoteID a cancel or status request names, the participant's CompID and
/// the risk answer's text. Every group is written on every entry, empty when it has nothing, so an
/// entry's length varies ([#length]).
///
/// Before 1.0.0 nothing older is read (the venue's rule: never misread old data): an entry without
/// the marker (schema versions 9 to 18) or of another version is refused, naming its version.
///
/// The enum-valued instrument terms travel as small codes, fixed by this codec's tables; a release that
/// changes a table raises the schema version. ADR 067 (T-0617, schema version 21): an instrument's terms carry its
/// notional basis, the price basis by [RfqEventCodec]'s codes; an `EOD_CUT` carries its venue command id in
/// `rfqId`.
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqCommandCodec {

    /// The first byte of an entry: no command type has this value.
    public static final int MARKER = 0xFF;
    /// The bytes before the block: the marker and the schema version.
    public static final int PREFIX_LENGTH = 2;
    /// The schema version this codec writes, and the only one it reads.
    public static final int SCHEMA_VERSION = RfqCommandEncoder.SCHEMA_VERSION;
    /// The length of the fixed block.
    public static final int BLOCK_LENGTH = RfqCommandEncoder.BLOCK_LENGTH;
    /// The length of an entry carrying nothing in its groups and var-data: the prefix, the block, six
    /// empty groups, three empty ASCII fields and an empty text.
    public static final int EMPTY_LENGTH = PREFIX_LENGTH + BLOCK_LENGTH
            + 6 * RfqCommandEncoder.NamedDealersEncoder.HEADER_SIZE
            + 3 * RfqCommandEncoder.clientIdHeaderLength() + RfqCommandEncoder.riskTextHeaderLength();

    /// A group's header.
    private static final int GROUP_HEADER_LENGTH = RfqCommandEncoder.NamedDealersEncoder.HEADER_SIZE;
    /// An ASCII var-data field's header.
    private static final int ASCII_HEADER_LENGTH = RfqCommandEncoder.clientIdHeaderLength();
    private static final int DEALER_LENGTH = RfqCommandEncoder.NamedDealersEncoder.sbeBlockLength();
    private static final int LINE_LENGTH = RfqCommandEncoder.LinesEncoder.sbeBlockLength();
    private static final int TERMS_LENGTH = RfqCommandEncoder.TermsEncoder.sbeBlockLength();
    private static final int FIRM_FACT_LENGTH = RfqCommandEncoder.DealerFirmsEncoder.sbeBlockLength();
    private static final int ALLOWED_LENGTH = RfqCommandEncoder.AllowedDealerFirmsEncoder.sbeBlockLength();
    private static final int SETTINGS_LENGTH = RfqCommandEncoder.RunSettingsEncoder.sbeBlockLength();

    /// The wire codes of the enum-valued terms: each constant's index in its table, fixed here.
    private static final RfqDisclosure[] DISCLOSURES = {
        RfqDisclosure.FULL_DISCLOSURE, RfqDisclosure.ANONYMOUS, RfqDisclosure.POST_TRADE};
    private static final RfqDealerFeedback[] FEEDBACKS = {
        RfqDealerFeedback.NONE, RfqDealerFeedback.TRADED_AWAY, RfqDealerFeedback.COVER, RfqDealerFeedback.BEST};
    private static final RfqQuoteLife[] QUOTE_LIVES = {RfqQuoteLife.PAST_CLOSE, RfqQuoteLife.END_AT_CLOSE};
    private static final RfqWindowType[] WINDOW_TYPES = {
        RfqWindowType.TIMER, RfqWindowType.MIN_DEALER, RfqWindowType.REQUESTER_CLOSE, RfqWindowType.FIRST_RESPONSE};

    private final RfqCommandEncoder encoder = new RfqCommandEncoder();
    private final RfqCommandDecoder decoder = new RfqCommandDecoder();

    /// Creates a codec.
    public RfqCommandCodec() {
    }

    /// Encodes a command. Allocates nothing but the risk answer's text bytes.
    ///
    /// @param command the command
    /// @param seqNo its number in the RFQ command log
    /// @param timestampMs the venue time it was taken at (epoch ms)
    /// @param buffer where to write, with room for [#length] of the command (or one that grows)
    /// @param offset the offset to write at
    /// @return the encoded length, [#length] of the command
    /// @throws IllegalArgumentException for a client id longer than [RfqCommand#MAX_CLIENT_ID_LENGTH], a
    ///     CompID longer than [RfqCommand#MAX_COMP_ID_LENGTH], or either not ASCII
    public int encode(final RfqCommand command, final long seqNo, final long timestampMs,
                      final MutableDirectBuffer buffer, final int offset) {
        checkAscii(command.clientId(), RfqCommand.MAX_CLIENT_ID_LENGTH, "client id");
        checkAscii(command.quoteClientId(), RfqCommand.MAX_CLIENT_ID_LENGTH, "dealer's quote id");
        checkAscii(command.compId(), RfqCommand.MAX_COMP_ID_LENGTH, "CompID");
        buffer.putByte(offset, (byte) MARKER);
        buffer.putByte(offset + 1, (byte) SCHEMA_VERSION);
        encoder.wrap(buffer, offset + PREFIX_LENGTH);
        encodeBlock(command, seqNo, timestampMs);
        int named = command.namedDealerCount();
        RfqCommandEncoder.NamedDealersEncoder dealers = encoder.namedDealersCount(named);
        for (int i = 0; i < named; i++) {
            dealers.next().dealerFirmId(command.namedDealer(i));
        }
        encodeLines(command);
        encodeTerms(command.instrumentTerms());
        encodeFirms(command);
        encodeSettings(command.runSettings());
        encoder.clientId(command.clientId());
        encoder.quoteClientId(command.quoteClientId());
        encoder.compId(command.compId());
        encoder.riskText(command.riskText());
        return PREFIX_LENGTH + encoder.encodedLength();
    }

    private void encodeBlock(final RfqCommand command, final long seqNo, final long timestampMs) {
        encoder.commandType((short) command.commandType())
                .side((short) command.side())
                .timerType((short) command.timerType())
                .quoteType((short) (command.quoteType() & 0xFF))
                .sessionId(command.sessionId())
                .rfqId(command.rfqId())
                .quoteId(command.quoteId())
                .instrumentId(command.instrumentId())
                .dealerId(command.dealerId())
                .bidPrice(command.bidPrice())
                .askPrice(command.askPrice())
                .bidQuantity(command.bidQuantity())
                .askQuantity(command.askQuantity())
                .quantity(command.quantity())
                .expireTimeMs(command.expireTimeMs())
                .requestRef(command.requestRef())
                .participantId(command.participantId())
                .firmId(command.firmId())
                .seqNo(seqNo)
                .timestampMs(timestampMs)
                .accountId(command.accountId())
                .responseSide((short) command.responseSide())
                .riskVerdict((short) command.riskVerdict())
                .blockedScopeKind((short) command.blockedScopeKind())
                .firmDeals(flag(command.firmDeals()))
                .checkId(command.checkId())
                .blockedScopeId(command.blockedScopeId())
                .relationshipsRestricted(flag(command.relationshipsRestricted()))
                .riskLegs((short) command.riskLegs());
    }

    private void encodeLines(final RfqCommand command) {
        int lineCount = command.lineCount();
        RfqCommandEncoder.LinesEncoder lines = encoder.linesCount(lineCount);
        for (int i = 0; i < lineCount; i++) {
            lines.next()
                    .lineRfqId(command.lineRfqId(i))
                    .lineQuantity(command.lineQuantity(i))
                    .lineExpireTimeMs(command.lineExpireTimeMs(i))
                    .lineInstrumentId(command.lineInstrumentId(i))
                    .lineAccountId(command.lineAccountId(i))
                    .lineSide((short) command.lineSide(i))
                    .lineQuoteType((short) (command.lineQuoteType(i) & 0xFF))
                    .lineNumber(command.lineNumber(i));
            int lineNamed = command.lineNamedDealerCount(i);
            RfqCommandEncoder.LinesEncoder.LineDealersEncoder lineDealers = lines.lineDealersCount(lineNamed);
            for (int d = 0; d < lineNamed; d++) {
                lineDealers.next().lineDealerFirmId(command.lineNamedDealer(i, d));
            }
            encodeLineTerms(lines, command.lineInstrumentTerms(i));
        }
    }

    private static void encodeLineTerms(final RfqCommandEncoder.LinesEncoder line,
                                        final @Nullable RfqInstrumentTerms terms) {
        RfqCommandEncoder.LinesEncoder.LineTermsEncoder group = line.lineTermsCount(terms == null ? 0 : 1);
        if (terms == null) {
            return;
        }
        group.next()
                .lineTermsMinQuoteSize(terms.minQuoteSize())
                .lineTermsWindowDurationMs(terms.windowDurationMs())
                .lineTermsMaxDealers(terms.maxDealers())
                .lineTermsMinDealers(terms.minDealers())
                .lineTermsAnonymousMinDealers(terms.anonymousMinDealers())
                .lineTermsWindowMinDealers(terms.windowMinDealers())
                .lineTermsDisclosure(wire(DISCLOSURES, terms.disclosure()))
                .lineTermsDealerFeedback(wire(FEEDBACKS, terms.dealerFeedback()))
                .lineTermsShowsSize(flag(terms.showsSize()))
                .lineTermsQuoteLife(wire(QUOTE_LIVES, terms.quoteLife()))
                .lineTermsSingleDealerWindow(flag(terms.singleDealerWindow()))
                .lineTermsSealedPresentation(flag(terms.sealedPresentation()))
                .lineTermsWindowType(wire(WINDOW_TYPES, terms.windowType()))
                .lineTermsDealerListKind((short) terms.dealerListKind())
                .lineTermsMultiplier(terms.notionalBasis().multiplier())
                .lineTermsPriceBasis((short) RfqEventCodec.priceBasisCode(terms.notionalBasis().priceBasis()));
        List<String> compIds = terms.dealerCompIds();
        RfqCommandEncoder.LinesEncoder.LineTermsEncoder.LineTermsDealersEncoder dealers =
                group.lineTermsDealersCount(compIds.size());
        for (final String compId : compIds) {
            checkAscii(compId, RfqCommand.MAX_COMP_ID_LENGTH, "dealer CompID");
            dealers.next().lineTermsDealerCompId(compId);
        }
    }

    private void encodeTerms(final @Nullable RfqInstrumentTerms terms) {
        RfqCommandEncoder.TermsEncoder group = encoder.termsCount(terms == null ? 0 : 1);
        if (terms == null) {
            return;
        }
        group.next()
                .termsMinQuoteSize(terms.minQuoteSize())
                .termsWindowDurationMs(terms.windowDurationMs())
                .termsMaxDealers(terms.maxDealers())
                .termsMinDealers(terms.minDealers())
                .termsAnonymousMinDealers(terms.anonymousMinDealers())
                .termsWindowMinDealers(terms.windowMinDealers())
                .termsDisclosure(wire(DISCLOSURES, terms.disclosure()))
                .termsDealerFeedback(wire(FEEDBACKS, terms.dealerFeedback()))
                .termsShowsSize(flag(terms.showsSize()))
                .termsQuoteLife(wire(QUOTE_LIVES, terms.quoteLife()))
                .termsSingleDealerWindow(flag(terms.singleDealerWindow()))
                .termsSealedPresentation(flag(terms.sealedPresentation()))
                .termsWindowType(wire(WINDOW_TYPES, terms.windowType()))
                .termsDealerListKind((short) terms.dealerListKind())
                .termsMultiplier(terms.notionalBasis().multiplier())
                .termsPriceBasis((short) RfqEventCodec.priceBasisCode(terms.notionalBasis().priceBasis()));
        List<String> compIds = terms.dealerCompIds();
        RfqCommandEncoder.TermsEncoder.TermsDealersEncoder dealers = group.termsDealersCount(compIds.size());
        for (final String compId : compIds) {
            checkAscii(compId, RfqCommand.MAX_COMP_ID_LENGTH, "dealer CompID");
            dealers.next().termsDealerCompId(compId);
        }
    }

    private void encodeFirms(final RfqCommand command) {
        int firmCount = command.dealerFirmCount();
        RfqCommandEncoder.DealerFirmsEncoder firms = encoder.dealerFirmsCount(firmCount);
        for (int i = 0; i < firmCount; i++) {
            firms.next()
                    .factFirmId(command.dealerFirmId(i))
                    .factDealerFirm(flag(command.dealerFirmDeals(i)))
                    .factMayAsk(flag(command.dealerFirmMayBeAsked(i)));
        }
        int allowedCount = command.allowedDealerFirmCount();
        RfqCommandEncoder.AllowedDealerFirmsEncoder allowed = encoder.allowedDealerFirmsCount(allowedCount);
        for (int i = 0; i < allowedCount; i++) {
            allowed.next().allowedFirmId(command.allowedDealerFirm(i));
        }
    }

    private void encodeSettings(final @Nullable RfqRunSettings settings) {
        RfqCommandEncoder.RunSettingsEncoder group = encoder.runSettingsCount(settings == null ? 0 : 1);
        if (settings == null) {
            return;
        }
        group.next()
                .runMaxTimerSeconds(settings.maxTimerSeconds())
                .runMinWindowSeconds(settings.minWindowSeconds())
                .runQuoteTimerHorizonMs(settings.quoteTimerHorizonMs())
                .runRiskAnswerTimeoutMs(settings.riskAnswerTimeoutMs())
                .runRememberedRfqs(settings.rememberedRfqs())
                .runPriceWeight(settings.priceWeight())
                .runSizeWeight(settings.sizeWeight())
                .runMaxConcurrentRfqs(settings.maxConcurrentRfqs())
                .runMaxDealers(settings.maxDealers())
                .runMaxPerRequesterInstrument(settings.maxPerRequesterInstrument())
                .runBestExecutionMaxQuotes(settings.bestExecutionMaxQuotes())
                .runSelectionTimeoutSeconds(settings.selectionTimeoutSeconds())
                .runNegotiationTimeoutSeconds(settings.negotiationTimeoutSeconds())
                .runListQuoteWindowSeconds(settings.listQuoteWindowSeconds())
                .runListSelectionTimeoutSeconds(settings.listSelectionTimeoutSeconds())
                .runRestartMode((short) settings.restartMode())
                .runAllowNegotiation(flag(settings.allowNegotiation()))
                .runAllowDealerQuoteUpdate(flag(settings.allowDealerQuoteUpdate()))
                .runQuantityMatchingPolicy((short) settings.quantityMatchingPolicy())
                .runExecutionMode((short) settings.executionMode())
                .runRequireQuoteTypeSpecification(flag(settings.requireQuoteTypeSpecification()))
                .runDefaultQuoteType((short) settings.defaultQuoteType())
                .runRequestDefaultQuoteType((short) settings.requestDefaultQuoteType())
                .runSelectionStrategy((short) settings.selectionStrategy())
                .runListRejectWholeList(flag(settings.listRejectWholeList()))
                .runListWholeListInvitation(flag(settings.listWholeListInvitation()))
                .runTrackDealerSessions(flag(settings.trackDealerSessions()))
                .runDealerLimitAction((short) settings.dealerLimitAction());
    }

    /// The encoded length of a command, every group and var-data field included.
    ///
    /// @param command the command
    /// @return the length in bytes
    public static int length(final RfqCommand command) {
        int length = EMPTY_LENGTH + command.namedDealerCount() * DEALER_LENGTH;
        for (int i = 0; i < command.lineCount(); i++) {
            length += LINE_LENGTH + GROUP_HEADER_LENGTH + command.lineNamedDealerCount(i) * DEALER_LENGTH
                    + GROUP_HEADER_LENGTH + termsLength(command.lineInstrumentTerms(i));
        }
        length += termsLength(command.instrumentTerms());
        length += command.dealerFirmCount() * FIRM_FACT_LENGTH + command.allowedDealerFirmCount() * ALLOWED_LENGTH;
        length += command.runSettings() != null ? SETTINGS_LENGTH : 0;
        length += command.clientId().length() + command.quoteClientId().length() + command.compId().length();
        return length + command.riskText().getBytes(StandardCharsets.UTF_8).length;
    }

    /// One instrument terms entry's length, past its group's header: 0 for none.
    private static int termsLength(final @Nullable RfqInstrumentTerms terms) {
        if (terms == null) {
            return 0;
        }
        int length = TERMS_LENGTH + GROUP_HEADER_LENGTH;
        for (final String compId : terms.dealerCompIds()) {
            length += ASCII_HEADER_LENGTH + compId.length();
        }
        return length;
    }

    /// Decodes a command.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @param length the entry's length
    /// @return the command, with its number and time
    /// @throws IllegalStateException for an entry of another schema version than [#SCHEMA_VERSION], or
    ///     one written before entries carried their version (versions 9 to 18)
    public Logged decode(final DirectBuffer buffer, final int offset, final int length) {
        checkVersion(buffer, offset, length);
        decoder.wrap(buffer, offset + PREFIX_LENGTH, RfqCommandDecoder.BLOCK_LENGTH, SCHEMA_VERSION);
        Block block = new Block(decoder.commandType(), decoder.sessionId(), decoder.side(), decoder.timerType(),
                decoder.quoteType(), decoder.rfqId(), decoder.quoteId(), decoder.instrumentId(), decoder.bidPrice(),
                decoder.askPrice(), decoder.bidQuantity(), decoder.askQuantity(), decoder.quantity(),
                decoder.expireTimeMs(), decoder.dealerId(), decoder.requestRef(), decoder.participantId(),
                decoder.seqNo(), decoder.timestampMs(), decoder.firmId(), decoder.accountId(),
                decoder.responseSide());
        int firmDeals = decoder.firmDeals();
        long checkId = decoder.checkId();
        int riskVerdict = decoder.riskVerdict();
        int blockedScopeKind = decoder.blockedScopeKind();
        int blockedScopeId = decoder.blockedScopeId();
        boolean restricted = decoder.relationshipsRestricted() != 0;
        RfqCommandDecoder.NamedDealersDecoder dealers = decoder.namedDealers();
        Integer[] named = new Integer[dealers.count()];
        for (int i = 0; i < named.length; i++) {
            named[i] = dealers.next().dealerFirmId();
        }
        List<Line> lines = decodeLines();
        RfqInstrumentTerms terms = decodeTerms();
        List<DealerFirm> firms = decodeFirms();
        RfqCommandDecoder.AllowedDealerFirmsDecoder allowedGroup = decoder.allowedDealerFirms();
        Integer[] allowed = new Integer[allowedGroup.count()];
        for (int i = 0; i < allowed.length; i++) {
            allowed[i] = allowedGroup.next().allowedFirmId();
        }
        RfqRunSettings settings = decodeSettings();
        Facts facts = new Facts(decoder.clientId(), decoder.quoteClientId(), decoder.compId(), firmDeals != 0,
                terms, firms, restricted, List.of(allowed), checkId, riskVerdict, decoder.riskText(),
                blockedScopeKind, blockedScopeId, settings, decoder.riskLegs());
        return block.logged(List.of(named), lines, facts);
    }

    /// Refuses an entry of any version but [#SCHEMA_VERSION].
    private static void checkVersion(final DirectBuffer buffer, final int offset, final int length) {
        if (length < PREFIX_LENGTH || (buffer.getByte(offset) & 0xFF) != MARKER) {
            throw new IllegalStateException("RFQ command log entry without a schema version (written under "
                    + "version 9 to 18); this release reads only version " + SCHEMA_VERSION);
        }
        int version = buffer.getByte(offset + 1) & 0xFF;
        if (version != SCHEMA_VERSION) {
            throw new IllegalStateException("RFQ command log entry of schema version " + version
                    + "; this release reads only version " + SCHEMA_VERSION);
        }
    }

    /// Reads the lines group of the wrapped entry, after its named dealers.
    ///
    /// @return the lines, in order
    private List<Line> decodeLines() {
        RfqCommandDecoder.LinesDecoder decoded = decoder.lines();
        Line[] read = new Line[decoded.count()];
        for (int i = 0; i < read.length; i++) {
            RfqCommandDecoder.LinesDecoder line = decoded.next();
            long rfqId = line.lineRfqId();
            long quantity = line.lineQuantity();
            long expireTimeMs = line.lineExpireTimeMs();
            int instrumentId = line.lineInstrumentId();
            int lineAccount = line.lineAccountId();
            int side = line.lineSide();
            int quoteType = line.lineQuoteType();
            int number = line.lineNumber();
            RfqCommandDecoder.LinesDecoder.LineDealersDecoder lineDealers = line.lineDealers();
            Integer[] lineNamed = new Integer[lineDealers.count()];
            for (int d = 0; d < lineNamed.length; d++) {
                lineNamed[d] = lineDealers.next().lineDealerFirmId();
            }
            read[i] = new Line(rfqId, instrumentId, side, quantity, expireTimeMs, quoteType, lineAccount,
                    List.of(lineNamed), number, decodeLineTerms(line));
        }
        return List.of(read);
    }

    private static @Nullable RfqInstrumentTerms decodeLineTerms(final RfqCommandDecoder.LinesDecoder line) {
        RfqCommandDecoder.LinesDecoder.LineTermsDecoder group = line.lineTerms();
        if (group.count() == 0) {
            return null;
        }
        RfqCommandDecoder.LinesDecoder.LineTermsDecoder t = group.next();
        long minQuoteSize = t.lineTermsMinQuoteSize();
        long windowDurationMs = t.lineTermsWindowDurationMs();
        int maxDealers = t.lineTermsMaxDealers();
        int minDealers = t.lineTermsMinDealers();
        int anonymousMin = t.lineTermsAnonymousMinDealers();
        int windowMin = t.lineTermsWindowMinDealers();
        RfqDisclosure disclosure = code(DISCLOSURES, t.lineTermsDisclosure(), "disclosure");
        RfqDealerFeedback feedback = code(FEEDBACKS, t.lineTermsDealerFeedback(), "dealer feedback");
        boolean showsSize = t.lineTermsShowsSize() != 0;
        RfqQuoteLife quoteLife = code(QUOTE_LIVES, t.lineTermsQuoteLife(), "quote life");
        boolean single = t.lineTermsSingleDealerWindow() != 0;
        boolean sealed = t.lineTermsSealedPresentation() != 0;
        RfqWindowType windowType = code(WINDOW_TYPES, t.lineTermsWindowType(), "window type");
        int listKind = t.lineTermsDealerListKind();
        NotionalBasis basis = basis(t.lineTermsPriceBasis(), t.lineTermsMultiplier());
        RfqCommandDecoder.LinesDecoder.LineTermsDecoder.LineTermsDealersDecoder dealers = t.lineTermsDealers();
        String[] compIds = new String[dealers.count()];
        for (int i = 0; i < compIds.length; i++) {
            compIds[i] = dealers.next().lineTermsDealerCompId();
        }
        return new RfqInstrumentTerms(disclosure, feedback, showsSize, minQuoteSize, quoteLife, maxDealers,
                minDealers, anonymousMin, single, sealed, windowType, windowDurationMs, windowMin, listKind,
                List.of(compIds), basis);
    }

    private @Nullable RfqInstrumentTerms decodeTerms() {
        RfqCommandDecoder.TermsDecoder group = decoder.terms();
        if (group.count() == 0) {
            return null;
        }
        RfqCommandDecoder.TermsDecoder t = group.next();
        long minQuoteSize = t.termsMinQuoteSize();
        long windowDurationMs = t.termsWindowDurationMs();
        int maxDealers = t.termsMaxDealers();
        int minDealers = t.termsMinDealers();
        int anonymousMin = t.termsAnonymousMinDealers();
        int windowMin = t.termsWindowMinDealers();
        RfqDisclosure disclosure = code(DISCLOSURES, t.termsDisclosure(), "disclosure");
        RfqDealerFeedback feedback = code(FEEDBACKS, t.termsDealerFeedback(), "dealer feedback");
        boolean showsSize = t.termsShowsSize() != 0;
        RfqQuoteLife quoteLife = code(QUOTE_LIVES, t.termsQuoteLife(), "quote life");
        boolean single = t.termsSingleDealerWindow() != 0;
        boolean sealed = t.termsSealedPresentation() != 0;
        RfqWindowType windowType = code(WINDOW_TYPES, t.termsWindowType(), "window type");
        int listKind = t.termsDealerListKind();
        NotionalBasis basis = basis(t.termsPriceBasis(), t.termsMultiplier());
        RfqCommandDecoder.TermsDecoder.TermsDealersDecoder dealers = t.termsDealers();
        String[] compIds = new String[dealers.count()];
        for (int i = 0; i < compIds.length; i++) {
            compIds[i] = dealers.next().termsDealerCompId();
        }
        return new RfqInstrumentTerms(disclosure, feedback, showsSize, minQuoteSize, quoteLife, maxDealers,
                minDealers, anonymousMin, single, sealed, windowType, windowDurationMs, windowMin, listKind,
                List.of(compIds), basis);
    }

    /// ADR 067 (T-0617, section 10): an instrument's notional basis, as its terms carry it.
    private static NotionalBasis basis(final short priceBasisCode, final long multiplier) {
        if (multiplier < 1) {
            throw new IllegalStateException("RFQ command entry with instrument terms of contract multiplier "
                    + multiplier);
        }
        return new NotionalBasis(RfqEventCodec.priceBasisOf(priceBasisCode), multiplier);
    }

    private List<DealerFirm> decodeFirms() {
        RfqCommandDecoder.DealerFirmsDecoder group = decoder.dealerFirms();
        DealerFirm[] firms = new DealerFirm[group.count()];
        for (int i = 0; i < firms.length; i++) {
            RfqCommandDecoder.DealerFirmsDecoder f = group.next();
            firms[i] = new DealerFirm(f.factFirmId(), f.factDealerFirm() != 0, f.factMayAsk() != 0);
        }
        return List.of(firms);
    }

    private @Nullable RfqRunSettings decodeSettings() {
        RfqCommandDecoder.RunSettingsDecoder group = decoder.runSettings();
        if (group.count() == 0) {
            return null;
        }
        RfqCommandDecoder.RunSettingsDecoder s = group.next();
        return new RfqRunSettings(s.runRestartMode(), s.runMaxConcurrentRfqs(), s.runMaxDealers(),
                s.runMaxPerRequesterInstrument(), s.runBestExecutionMaxQuotes(), s.runMaxTimerSeconds(),
                s.runMinWindowSeconds(), s.runQuoteTimerHorizonMs(), s.runSelectionTimeoutSeconds(),
                s.runNegotiationTimeoutSeconds(), s.runRiskAnswerTimeoutMs(), s.runAllowNegotiation() != 0,
                s.runAllowDealerQuoteUpdate() != 0, s.runQuantityMatchingPolicy(), s.runExecutionMode(),
                s.runRequireQuoteTypeSpecification() != 0, s.runDefaultQuoteType(), s.runRequestDefaultQuoteType(),
                s.runSelectionStrategy(), s.runPriceWeight(), s.runSizeWeight(), s.runListRejectWholeList() != 0,
                s.runListWholeListInvitation() != 0, s.runListQuoteWindowSeconds(),
                s.runListSelectionTimeoutSeconds(), s.runRememberedRfqs(), s.runTrackDealerSessions() != 0,
                s.runDealerLimitAction());
    }

    private static short flag(final boolean value) {
        return (short) (value ? 1 : 0);
    }

    /// The wire code of an enum constant: its index in its table.
    private static <E extends Enum<E>> short wire(final E[] values, final E value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == value) {
                return (short) i;
            }
        }
        throw new IllegalArgumentException("RFQ instrument terms value without a wire code: " + value);
    }

    /// The enum constant a wire code stands for.
    private static <E> E code(final E[] values, final int code, final String what) {
        if (code < 0 || code >= values.length) {
            throw new IllegalStateException("RFQ command log entry with an unknown " + what + " code " + code);
        }
        return values[code];
    }

    /// Refuses a string the log could not keep as it is.
    private static void checkAscii(final CharSequence value, final int max, final String what) {
        int length = value.length();
        if (length > max) {
            throw new IllegalArgumentException("RFQ " + what + " of " + length + " characters, over " + max);
        }
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c > 0x7F) {
                throw new IllegalArgumentException("RFQ " + what + " not ASCII: " + value);
            }
        }
    }

    /// The fixed block of an entry, as read.
    private record Block(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                         long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                         long askQuantity, long quantity, long expireTimeMs, int dealerId, long requestRef,
                         int participantId, long seqNo, long timestampMs, int firmId, int accountId,
                         int responseSide) {

        Logged logged(final List<Integer> named, final List<Line> lines, final Facts facts) {
            return new Logged(commandType, sessionId, side, timerType, quoteType, rfqId, quoteId, instrumentId,
                    bidPrice, askPrice, bidQuantity, askQuantity, quantity, expireTimeMs, dealerId, requestRef,
                    participantId, seqNo, timestampMs, firmId, named, accountId, lines, responseSide, facts);
        }
    }

    /// ADR 065 (T-0310): what the command log says of a dealer firm a QuoteRequest names, or whose
    /// dealer an instrument's list holds.
    ///
    /// @param firmId the firm
    /// @param deals whether it is a dealer firm
    /// @param mayBeAsked whether the requester's firm may ask it
    public record DealerFirm(int firmId, boolean deals, boolean mayBeAsked) {
    }

    /// ADR 065 (T-0310): the fields of a command that make the engine replayable, as the log keeps them.
    ///
    /// @param clientId the client's own id for the message, empty when none
    /// @param quoteClientId the dealer's own QuoteID a cancel or status request names, empty when none
    /// @param compId a logon's CompID, empty when none
    /// @param firmDeals whether a logging-on participant's firm deals
    /// @param instrumentTerms a single request's instrument terms, or `null`
    /// @param dealerFirms the facts about the dealer firms a request names or its lists hold
    /// @param relationshipsRestricted whether the requester may ask only `allowedDealerFirms`
    /// @param allowedDealerFirms the dealer firms a restricted requester may ask
    /// @param checkId a risk answer's check id, 0 when none
    /// @param riskVerdict a risk answer's verdict
    /// @param riskText a refusing risk answer's text, empty when none
    /// @param blockedScopeKind a blocked dealer's scope kind
    /// @param blockedScopeId a blocked dealer's scope id, 0 when none
    /// @param runSettings the start command's run settings, or `null`
    /// @param riskLegs a risk answer's legs (ADR 066): [RfqCommand#RISK_LEGS_BOTH] and the other `RISK_LEG` bits
    public record Facts(String clientId, String quoteClientId, String compId, boolean firmDeals,
                        @Nullable RfqInstrumentTerms instrumentTerms, List<DealerFirm> dealerFirms,
                        boolean relationshipsRestricted, List<Integer> allowedDealerFirms, long checkId,
                        int riskVerdict, String riskText, int blockedScopeKind, int blockedScopeId,
                        @Nullable RfqRunSettings runSettings, int riskLegs) {

        /// A command carrying none of them.
        public static final Facts NONE = new Facts("", "", "", false, null, List.of(), false, List.of(), 0L,
                RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0, null);

        /// The facts of a command whose risk answer, if any, answers both legs.
        ///
        /// @param clientIdArg the client's own id for the message, empty when none
        /// @param quoteClientIdArg the dealer's own QuoteID a cancel or status request names, empty when none
        /// @param compIdArg a logon's CompID, empty when none
        /// @param firmDealsArg whether a logging-on participant's firm deals
        /// @param instrumentTermsArg a single request's instrument terms, or `null`
        /// @param dealerFirmsArg the facts about the dealer firms a request names or its lists hold
        /// @param relationshipsRestrictedArg whether the requester may ask only the allowed dealer firms
        /// @param allowedDealerFirmsArg the dealer firms a restricted requester may ask
        /// @param checkIdArg a risk answer's check id, 0 when none
        /// @param riskVerdictArg a risk answer's verdict
        /// @param riskTextArg a refusing risk answer's text, empty when none
        /// @param blockedScopeKindArg a blocked dealer's scope kind
        /// @param blockedScopeIdArg a blocked dealer's scope id, 0 when none
        /// @param runSettingsArg the start command's run settings, or `null`
        public Facts(final String clientIdArg, final String quoteClientIdArg, final String compIdArg, final
                boolean firmDealsArg, final @Nullable RfqInstrumentTerms instrumentTermsArg, final
                List<DealerFirm> dealerFirmsArg, final boolean relationshipsRestrictedArg, final List<Integer>
                allowedDealerFirmsArg, final long checkIdArg, final int riskVerdictArg, final String
                riskTextArg, final int blockedScopeKindArg, final int blockedScopeIdArg, final @Nullable
                RfqRunSettings runSettingsArg) {
            this(clientIdArg, quoteClientIdArg, compIdArg, firmDealsArg, instrumentTermsArg, dealerFirmsArg,
                    relationshipsRestrictedArg, allowedDealerFirmsArg, checkIdArg, riskVerdictArg, riskTextArg,
                    blockedScopeKindArg, blockedScopeIdArg, runSettingsArg, RfqCommand.RISK_LEGS_BOTH);
        }

        /// Keeps unmodifiable copies of the lists.
        public Facts {
            dealerFirms = List.copyOf(dealerFirms);
            allowedDealerFirms = List.copyOf(allowedDealerFirms);
        }
    }

    /// T-0355: a line of an RFQ list as the command log keeps it.
    ///
    /// @param rfqId the line's RFQ id
    /// @param instrumentId its instrument
    /// @param side the requester's side
    /// @param quantity its quantity
    /// @param expireTimeMs the requester's ExpireTime, 0 when none
    /// @param quoteType the QuoteType asked for, 0xFF when not given
    /// @param accountId the requester's account, 0 when none
    /// @param namedDealers the dealer firms the line names; empty when it asks all
    /// @param number the line's place in the request, counted from 1 (T-0379)
    /// @param terms the line's instrument terms (ADR 065), or `null`
    public record Line(long rfqId, int instrumentId, int side, long quantity, long expireTimeMs, int quoteType,
                       int accountId, List<Integer> namedDealers, int number, @Nullable RfqInstrumentTerms terms) {

        /// Keeps an unmodifiable copy of the named firms.
        public Line {
            namedDealers = List.copyOf(namedDealers);
        }

        /// A line without instrument terms.
        ///
        /// @param rfqIdArg the line's RFQ id
        /// @param instrumentIdArg its instrument
        /// @param sideArg the requester's side
        /// @param quantityArg its quantity
        /// @param expireTimeMsArg the requester's ExpireTime, 0 when none
        /// @param quoteTypeArg the QuoteType asked for, 0xFF when not given
        /// @param accountIdArg the requester's account, 0 when none
        /// @param namedDealersArg the dealer firms the line names; empty when it asks all
        /// @param numberArg the line's place in the request, counted from 1
        public Line(final long rfqIdArg, final int instrumentIdArg, final int sideArg, final long quantityArg,
                    final long expireTimeMsArg, final int quoteTypeArg, final int accountIdArg,
                    final List<Integer> namedDealersArg, final int numberArg) {
            this(rfqIdArg, instrumentIdArg, sideArg, quantityArg, expireTimeMsArg, quoteTypeArg, accountIdArg,
                    namedDealersArg, numberArg, null);
        }
    }

    /// A command read back from the RFQ command log.
    ///
    /// @param commandType the command type
    /// @param sessionId the session, or a dealer's id
    /// @param side the side
    /// @param timerType the timer type
    /// @param quoteType the QuoteType, 0xFF when not given
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    /// @param instrumentId the instrument
    /// @param bidPrice the bid
    /// @param askPrice the offer
    /// @param bidQuantity the bid size
    /// @param askQuantity the offer size
    /// @param quantity the quantity
    /// @param expireTimeMs the expiry
    /// @param dealerId the dealer
    /// @param requestRef the session layer's reference
    /// @param participantId the participant
    /// @param seqNo its number in the log
    /// @param timestampMs the venue time it was taken at
    /// @param firmId the requesting (or logging-on) session's firm (T-0311), 0 when none
    /// @param namedDealers the dealer firms a QuoteRequest names (T-0311); empty when it asks all
    /// @param accountId the sender's account (T-0307), 0 when none
    /// @param lines an RFQ list's lines, or a pass's (T-0355); empty for anything else
    /// @param responseSide the side a requester's QuoteResponse names (T-0312), 0 when none
    /// @param facts the fields ADR 065 adds (T-0310)
    public record Logged(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                         long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                         long askQuantity, long quantity, long expireTimeMs, int dealerId, long requestRef,
                         int participantId, long seqNo, long timestampMs, int firmId, List<Integer> namedDealers,
                         int accountId, List<Line> lines, int responseSide, Facts facts)
            implements RfqCommand {

        /// Keeps unmodifiable copies of the named firms and the lines.
        public Logged {
            namedDealers = List.copyOf(namedDealers);
            lines = List.copyOf(lines);
        }

        /// A command carrying none of the fields ADR 065 adds.
        ///
        /// @param commandTypeArg the command type
        /// @param sessionIdArg the session, or a dealer's id
        /// @param sideArg the side
        /// @param timerTypeArg the timer type
        /// @param quoteTypeArg the QuoteType, 0xFF when not given
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param bidPriceArg the bid
        /// @param askPriceArg the offer
        /// @param bidQuantityArg the bid size
        /// @param askQuantityArg the offer size
        /// @param quantityArg the quantity
        /// @param expireTimeMsArg the expiry
        /// @param dealerIdArg the dealer
        /// @param requestRefArg the session layer's reference
        /// @param participantIdArg the participant
        /// @param seqNoArg its number in the log
        /// @param timestampMsArg the venue time it was taken at
        /// @param firmIdArg the requesting session's firm, 0 when none
        /// @param namedDealersArg the dealer firms a QuoteRequest names
        /// @param accountIdArg the sender's account, 0 when none
        /// @param linesArg an RFQ list's lines, or a pass's
        /// @param responseSideArg the side a requester's QuoteResponse names, 0 when none
        public Logged(final int commandTypeArg, final int sessionIdArg, final int sideArg, final int timerTypeArg,
                      final int quoteTypeArg, final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg,
                      final long bidPriceArg, final long askPriceArg, final long bidQuantityArg,
                      final long askQuantityArg, final long quantityArg, final long expireTimeMsArg,
                      final int dealerIdArg, final long requestRefArg, final int participantIdArg, final long seqNoArg,
                      final long timestampMsArg, final int firmIdArg, final List<Integer> namedDealersArg,
                      final int accountIdArg, final List<Line> linesArg, final int responseSideArg) {
            this(commandTypeArg, sessionIdArg, sideArg, timerTypeArg, quoteTypeArg, rfqIdArg, quoteIdArg,
                    instrumentIdArg, bidPriceArg, askPriceArg, bidQuantityArg, askQuantityArg, quantityArg,
                    expireTimeMsArg, dealerIdArg, requestRefArg, participantIdArg, seqNoArg, timestampMsArg,
                    firmIdArg, namedDealersArg, accountIdArg, linesArg, responseSideArg, Facts.NONE);
        }

        /// A command naming no response side (T-0312).
        ///
        /// @param commandTypeArg the command type
        /// @param sessionIdArg the session, or a dealer's id
        /// @param sideArg the side
        /// @param timerTypeArg the timer type
        /// @param quoteTypeArg the QuoteType, 0xFF when not given
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param bidPriceArg the bid
        /// @param askPriceArg the offer
        /// @param bidQuantityArg the bid size
        /// @param askQuantityArg the offer size
        /// @param quantityArg the quantity
        /// @param expireTimeMsArg the expiry
        /// @param dealerIdArg the dealer
        /// @param requestRefArg the session layer's reference
        /// @param participantIdArg the participant
        /// @param seqNoArg its number in the log
        /// @param timestampMsArg the venue time it was taken at
        /// @param firmIdArg the requesting session's firm, 0 when none
        /// @param namedDealersArg the dealer firms a QuoteRequest names
        /// @param accountIdArg the sender's account, 0 when none
        /// @param linesArg an RFQ list's lines, or a pass's
        public Logged(final int commandTypeArg, final int sessionIdArg, final int sideArg, final int timerTypeArg,
                      final int quoteTypeArg, final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg,
                      final long bidPriceArg, final long askPriceArg, final long bidQuantityArg,
                      final long askQuantityArg, final long quantityArg, final long expireTimeMsArg,
                      final int dealerIdArg, final long requestRefArg, final int participantIdArg, final long seqNoArg,
                      final long timestampMsArg, final int firmIdArg, final List<Integer> namedDealersArg,
                      final int accountIdArg, final List<Line> linesArg) {
            this(commandTypeArg, sessionIdArg, sideArg, timerTypeArg, quoteTypeArg, rfqIdArg, quoteIdArg,
                    instrumentIdArg, bidPriceArg, askPriceArg, bidQuantityArg, askQuantityArg, quantityArg,
                    expireTimeMsArg, dealerIdArg, requestRefArg, participantIdArg, seqNoArg, timestampMsArg,
                    firmIdArg, namedDealersArg, accountIdArg, linesArg, RfqCommand.RESPONSE_SIDE_NONE);
        }

        /// A command with no lines.
        ///
        /// @param commandTypeArg the command type
        /// @param sessionIdArg the session, or a dealer's id
        /// @param sideArg the side
        /// @param timerTypeArg the timer type
        /// @param quoteTypeArg the QuoteType, 0xFF when not given
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param bidPriceArg the bid
        /// @param askPriceArg the offer
        /// @param bidQuantityArg the bid size
        /// @param askQuantityArg the offer size
        /// @param quantityArg the quantity
        /// @param expireTimeMsArg the expiry
        /// @param dealerIdArg the dealer
        /// @param requestRefArg the session layer's reference
        /// @param participantIdArg the participant
        /// @param seqNoArg its number in the log
        /// @param timestampMsArg the venue time it was taken at
        /// @param firmIdArg the requesting session's firm, 0 when none
        /// @param namedDealersArg the dealer firms a QuoteRequest names
        /// @param accountIdArg the sender's account, 0 when none
        public Logged(final int commandTypeArg, final int sessionIdArg, final int sideArg, final int timerTypeArg,
                      final int quoteTypeArg, final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg,
                      final long bidPriceArg, final long askPriceArg, final long bidQuantityArg,
                      final long askQuantityArg, final long quantityArg, final long expireTimeMsArg,
                      final int dealerIdArg, final long requestRefArg, final int participantIdArg, final long seqNoArg,
                      final long timestampMsArg, final int firmIdArg, final List<Integer> namedDealersArg,
                      final int accountIdArg) {
            this(commandTypeArg, sessionIdArg, sideArg, timerTypeArg, quoteTypeArg, rfqIdArg, quoteIdArg,
                    instrumentIdArg, bidPriceArg, askPriceArg, bidQuantityArg, askQuantityArg, quantityArg,
                    expireTimeMsArg, dealerIdArg, requestRefArg, participantIdArg, seqNoArg, timestampMsArg,
                    firmIdArg, namedDealersArg, accountIdArg, List.of());
        }

        @Override
        public int lineCount() {
            return lines.size();
        }

        @Override
        public long lineRfqId(final int line) {
            return lines.get(line).rfqId();
        }

        @Override
        public int lineInstrumentId(final int line) {
            return lines.get(line).instrumentId();
        }

        @Override
        public int lineSide(final int line) {
            return lines.get(line).side();
        }

        @Override
        public long lineQuantity(final int line) {
            return lines.get(line).quantity();
        }

        @Override
        public long lineExpireTimeMs(final int line) {
            return lines.get(line).expireTimeMs();
        }

        @Override
        public int lineQuoteType(final int line) {
            return lines.get(line).quoteType();
        }

        @Override
        public int lineAccountId(final int line) {
            return lines.get(line).accountId();
        }

        @Override
        public int lineNamedDealerCount(final int line) {
            return lines.get(line).namedDealers().size();
        }

        @Override
        public int lineNumber(final int line) {
            return lines.get(line).number();
        }

        @Override
        public int lineNamedDealer(final int line, final int index) {
            return lines.get(line).namedDealers().get(index);
        }

        @Override
        public @Nullable RfqInstrumentTerms lineInstrumentTerms(final int line) {
            return lines.get(line).terms();
        }

        @Override
        public int namedDealerCount() {
            return namedDealers.size();
        }

        @Override
        public int namedDealer(final int index) {
            return namedDealers.get(index);
        }

        @Override
        public String clientId() {
            return facts.clientId();
        }

        @Override
        public String quoteClientId() {
            return facts.quoteClientId();
        }

        @Override
        public String compId() {
            return facts.compId();
        }

        @Override
        public boolean firmDeals() {
            return facts.firmDeals();
        }

        @Override
        public @Nullable RfqInstrumentTerms instrumentTerms() {
            return facts.instrumentTerms();
        }

        @Override
        public int dealerFirmCount() {
            return facts.dealerFirms().size();
        }

        @Override
        public int dealerFirmId(final int index) {
            return facts.dealerFirms().get(index).firmId();
        }

        @Override
        public boolean dealerFirmDeals(final int index) {
            return facts.dealerFirms().get(index).deals();
        }

        @Override
        public boolean dealerFirmMayBeAsked(final int index) {
            return facts.dealerFirms().get(index).mayBeAsked();
        }

        @Override
        public boolean relationshipsRestricted() {
            return facts.relationshipsRestricted();
        }

        @Override
        public int allowedDealerFirmCount() {
            return facts.allowedDealerFirms().size();
        }

        @Override
        public int allowedDealerFirm(final int index) {
            return facts.allowedDealerFirms().get(index);
        }

        @Override
        public long checkId() {
            return facts.checkId();
        }

        @Override
        public int riskVerdict() {
            return facts.riskVerdict();
        }

        @Override
        public String riskText() {
            return facts.riskText();
        }

        @Override
        public int blockedScopeKind() {
            return facts.blockedScopeKind();
        }

        @Override
        public int blockedScopeId() {
            return facts.blockedScopeId();
        }

        @Override
        public @Nullable RfqRunSettings runSettings() {
            return facts.runSettings();
        }

        @Override
        public int riskLegs() {
            return facts.riskLegs() == 0 ? RISK_LEGS_BOTH : facts.riskLegs();
        }
    }
}
