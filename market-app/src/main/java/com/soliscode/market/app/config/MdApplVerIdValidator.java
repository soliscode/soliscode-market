package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.marketdata.fixmd.MdArtioFixFramer;
import com.soliscode.market.session.SessionOutboundWriter;

import io.aeron.Publication;
import uk.co.real_logic.artio.session.Session;

/// T-0034 / ADR-034 — enforces F-038 **Rule DIC-4** on the market-data path:
/// per-message `ApplVerID (1128)` validation. When an inbound application
/// message on a FIXT.1.1-bound session carries a per-message `ApplVerID` that
/// overrides the session default with an **unsupported** application version,
/// the venue emits a session-level `Reject (35=3)` with
/// `SessionRejectReason (373) = 18` ("InvalidUnsupportedApplicationVersion")
/// and drops the message.
///
/// "Supported" is defined as the application version the session's bound plugin
/// speaks — i.e. the plugin manifest's `ApplVerID`. A per-message `1128` equal
/// to that value is accepted (a redundant but legal restatement of the session
/// default); any other value is rejected. `SessionRejectReason=18` is
/// FIXT.1.1-only (Rule DIC-4), so sessions bound to a non-FIXT (FIX 4.4) plugin
/// — whose manifest carries no `ApplVerID` — are never subject to this check.
///
/// **Threading.** Invoked only on the single market-data `FixLibrary` poll
/// thread (every `MdArtioSessionHandler.onMessage` runs there), so the reusable
/// framer + reject-body buffer are single-threaded and need no synchronisation.
public final class MdApplVerIdValidator {

    private static final Logger LOG = LoggerFactory.getLogger(MdApplVerIdValidator.class);

    private static final byte SOH = 0x01;
    private static final byte[] MSG_TYPE_REJECT = "35=3".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_45 = "45=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_371 = "371=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_373 = "373=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAG_58 = "58=".getBytes(StandardCharsets.US_ASCII);

    /// `RefTagID (371)` value — the tag that caused the reject (`ApplVerID`).
    private static final byte[] REF_TAG_ID_1128 = "1128".getBytes(StandardCharsets.US_ASCII);
    /// `SessionRejectReason (373) = 18` — InvalidUnsupportedApplicationVersion.
    private static final byte[] SESSION_REJECT_REASON_18 = "18".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REJECT_TEXT =
            "Unsupported ApplVerID".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BEGIN_STRING_FIXT11 = "8=FIXT.1.1".getBytes(StandardCharsets.US_ASCII);

    private final Function<String, Optional<String>> formatIdByCompId;
    private final Function<String, Optional<String>> applVerIdByFormatId;
    private final MdArtioFixFramer rejectFramer = new MdArtioFixFramer(256);
    private final byte[] rejectBody = new byte[128];

    /// Creates the validator.
    ///
    /// @param formatIdByCompIdArg    resolves a session's client `CompID` to its
    ///                               bound `formatId` (the dialect resolver's
    ///                               `resolveFormatId`); empty when unbound
    /// @param applVerIdByFormatIdArg resolves a `formatId` to its plugin
    ///                               manifest's `ApplVerID`; empty for a non-FIXT
    ///                               (FIX 4.4) plugin
    public MdApplVerIdValidator(
            final Function<String, Optional<String>> formatIdByCompIdArg,
            final Function<String, Optional<String>> applVerIdByFormatIdArg) {
        this.formatIdByCompId = Objects.requireNonNull(formatIdByCompIdArg, "formatIdByCompId");
        this.applVerIdByFormatId =
                Objects.requireNonNull(applVerIdByFormatIdArg, "applVerIdByFormatId");
    }

    /// Validates a per-message `ApplVerID (1128)` for the given session. Returns
    /// `true` (accept, dispatch the message) when there is no override, the
    /// session is non-FIXT, or the override matches the session's supported
    /// application version; returns `false` (reject already emitted, drop the
    /// message) when the override is an unsupported version.
    ///
    /// @param session         the inbound session
    /// @param applVerIdAscii  buffer holding the per-message `ApplVerID` bytes;
    ///                        ignored when `applVerIdLength == 0`
    /// @param applVerIdLength valid `ApplVerID` bytes (`0` = field absent)
    /// @return `true` to accept and dispatch; `false` if rejected
    public boolean validate(final Session session,
                            final byte[] applVerIdAscii, final int applVerIdLength) {
        if (applVerIdLength == 0) {
            return true;
        }
        final String clientCompId = session.compositeKey().remoteCompId();
        final Optional<String> formatId = formatIdByCompId.apply(clientCompId);
        if (formatId.isEmpty()) {
            return true;
        }
        final Optional<String> supported = applVerIdByFormatId.apply(formatId.get());
        if (supported.isEmpty()) {
            // Non-FIXT (FIX 4.4) session — SessionRejectReason=18 is FIXT.1.1-only.
            return true;
        }
        final String got = new String(applVerIdAscii, 0, applVerIdLength, StandardCharsets.US_ASCII);
        if (supported.get().equals(got)) {
            return true;
        }
        LOG.warn("DIC-4: rejecting unsupported per-message ApplVerID '{}' (session supports '{}'):"
                + " session={} compId={}", got, supported.get(), session.id(), clientCompId);
        sendReject(session, supported.get());
        return false;
    }

    /// Emits a `Reject (35=3)` with `RefSeqNum (45)`, `RefTagID (371)=1128`,
    /// `SessionRejectReason (373)=18`, and `Text (58)`. Framed as FIXT.1.1 with
    /// the session's supported `ApplVerID` in the header.
    private void sendReject(final Session session, final String supportedApplVerId) {
        if (!session.isActive()) {
            return;
        }
        final int refSeqNum = session.lastReceivedMsgSeqNum();
        final int bodyLen = buildRejectBody(refSeqNum);
        if (bodyLen < 0) {
            LOG.warn("DIC-4 reject body too large to frame: session={}", session.id());
            return;
        }
        final byte[] sender = session.compositeKey().localCompId()
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] target = session.compositeKey().remoteCompId()
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] applVerId = supportedApplVerId.getBytes(StandardCharsets.US_ASCII);
        // T-0259: the sequence number is taken under the publication lock, with the send: the
        // market-data writer thread sends on this session too.
        final long position = SessionOutboundWriter.sendNextInSequence(session,
                new SessionOutboundWriter.SequencedFrame() {
                    @Override
                    public void frame(final int seqNum) {
                        rejectFramer.frame(
                                rejectBody, 0, bodyLen,
                                rejectBody, 0, 0, /*spliceOffset=*/ -1,
                                sender, 0, sender.length,
                                target, 0, target.length,
                                BEGIN_STRING_FIXT11, applVerId, 0, applVerId.length,
                                seqNum, RealTime.millis());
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
                },
                /*messageType=*/ (long) '3');
        if (position < 0L) {
            final boolean backPressure = position == Publication.BACK_PRESSURED
                    || position == Publication.ADMIN_ACTION;
            LOG.warn("DIC-4 reject trySend failed (position={}{}): session={}",
                    position, backPressure ? ", back-pressured" : "", session.id());
        }
    }

    /// Builds the `35=3` reject body
    /// (`35=3<SOH>45=<refSeq><SOH>371=1128<SOH>373=18<SOH>58=<text><SOH>`) into
    /// [#rejectBody]. Returns the body length, or `-1` on overflow.
    private int buildRejectBody(final int refSeqNum) {
        final byte[] refSeq = Integer.toString(refSeqNum).getBytes(StandardCharsets.US_ASCII);
        final int total = MSG_TYPE_REJECT.length + 1
                + TAG_45.length + refSeq.length + 1
                + TAG_371.length + REF_TAG_ID_1128.length + 1
                + TAG_373.length + SESSION_REJECT_REASON_18.length + 1
                + TAG_58.length + REJECT_TEXT.length + 1;
        if (total > rejectBody.length) {
            return -1;
        }
        int pos = 0;
        pos = put(pos, MSG_TYPE_REJECT);
        rejectBody[pos++] = SOH;
        pos = put(pos, TAG_45);
        pos = put(pos, refSeq);
        rejectBody[pos++] = SOH;
        pos = put(pos, TAG_371);
        pos = put(pos, REF_TAG_ID_1128);
        rejectBody[pos++] = SOH;
        pos = put(pos, TAG_373);
        pos = put(pos, SESSION_REJECT_REASON_18);
        rejectBody[pos++] = SOH;
        pos = put(pos, TAG_58);
        pos = put(pos, REJECT_TEXT);
        rejectBody[pos++] = SOH;
        return pos;
    }

    private int put(final int pos, final byte[] src) {
        System.arraycopy(src, 0, rejectBody, pos, src.length);
        return pos + src.length;
    }
}
