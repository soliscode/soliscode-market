/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.AbstractStandardMdFormatPlugin;

/// In-tree reference plugin for the standard **FIX 5.0 SP2** market-data dialect
/// over **FIXT.1.1** transport (T-0034 / ADR-034).
///
/// A separate, independently-versionable plugin from
/// [com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin]:
/// distinct `formatId` (`fix.5.0sp2.standard`), `schemaVersion`, and
/// `ServiceLoader` entry, so it can be enabled, disabled, or upgraded on its own
/// (`market.md-fix.plugins.fix.5.0sp2.standard.enabled`). It **shares** the
/// version-stable MD body encoding with the FIX 4.4 plugin via
/// [AbstractStandardMdFormatPlugin] — the `35=W`/`35=X`/`35=f`/`35=h` body tag
/// set is identical across FIX 4.4 and FIX 5.0 SP2; the version difference
/// (`BeginString=FIXT.1.1`, `ApplVerID=9`) rides in the session header, which the
/// platform's `MdArtioFixFramer` owns.
///
/// **Manifest.** `beginString = "FIXT.1.1"` and `applVerId = "9"` (FIX.5.0SP2),
/// satisfying the F-038 DIA-5 rule that a FIXT.1.1 plugin MUST declare an
/// `ApplVerID`. The `35=BW`/`35=BX` application-sequencing (REPLAY) messages of
/// T-0169 attach to this plugin when that carrier is wired.
public final class Fix50Sp2StandardPlugin extends AbstractStandardMdFormatPlugin {

    /// Canonical `formatId` for this plugin.
    public static final String FORMAT_ID = "fix.5.0sp2.standard";

    /// SPI schema version implemented by this plugin.
    public static final int SCHEMA_VERSION = 1;

    /// T-0175 — `ApplResponseType (1348) = 0` ("Request proceeding") for a
    /// `35=BX` ack sent ahead of the retained `35=X` re-stream.
    public static final int APPL_RESPONSE_TYPE_REQUEST_PROCEEDING = 0;
    /// T-0175 — `ApplResponseType (1348) = 2` ("Request completed - no data
    /// found") for a `35=BX` ack when there is nothing to replay (unknown /
    /// unsubscribed symbol, malformed range, or aged-out — no `35=X` follows).
    public static final int APPL_RESPONSE_TYPE_NO_DATA = 2;

    private static final byte SOH = 0x01;
    /// `35=BX` body prefix. The platform `MdArtioFixFramer` reads the
    /// `35=<MsgType><SOH>` prefix and prepends the FIXT.1.1 session header
    /// (`8=FIXT.1.1`, `34/49/56/52`, `1128=9`) + `9=`/`10=`.
    private static final byte[] MSG_TYPE_APPL_MSG_REQ_ACK =
            "35=BX".getBytes(StandardCharsets.US_ASCII);
    /// `35=BY` ApplicationMessageReport body prefix.
    private static final byte[] MSG_TYPE_APPL_MSG_REPORT =
            "35=BY".getBytes(StandardCharsets.US_ASCII);
    /// `ApplReqID (1346)` tag prefix — echoes the request's correlation id.
    private static final byte[] TAG_APPL_REQ_ID = "1346=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplReqType (1347) = 0` — retransmission of indexed application messages.
    private static final byte[] TAG_APPL_REQ_TYPE_RETRANSMIT =
            "1347=0".getBytes(StandardCharsets.US_ASCII);
    /// `ApplResponseType (1348)` tag prefix.
    private static final byte[] TAG_APPL_RESPONSE_TYPE = "1348=".getBytes(StandardCharsets.US_ASCII);
    /// `NoApplIDs (1351) = 1` — the single application-identifier group entry
    /// (FIX 5.0 SP2 application-sequencing; T-0177).
    private static final byte[] TAG_NO_APPL_IDS_ONE = "1351=1".getBytes(StandardCharsets.US_ASCII);
    /// `RefApplID (1355)` tag prefix — the application-stream id (= the
    /// instrument Symbol, per ADR-035).
    private static final byte[] TAG_REF_APPL_ID = "1355=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplBegSeqNum (1182)` tag prefix.
    private static final byte[] TAG_APPL_BEG_SEQ_NUM = "1182=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplEndSeqNum (1183)` tag prefix.
    private static final byte[] TAG_APPL_END_SEQ_NUM = "1183=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplReportID (1356)` tag prefix (35=BY).
    private static final byte[] TAG_APPL_REPORT_ID = "1356=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplReportType (1426) = 3` — ApplLastSeqNum (retransmission complete; the
    /// last application sequence number of the resent range follows in 1357).
    private static final byte[] TAG_APPL_REPORT_TYPE_LAST_SEQ_NUM =
            "1426=3".getBytes(StandardCharsets.US_ASCII);
    /// `ApplLastSeqNum (1357)` tag prefix (35=BY).
    private static final byte[] TAG_APPL_LAST_SEQ_NUM = "1357=".getBytes(StandardCharsets.US_ASCII);

    /// `BeginString (8)` served by this plugin — FIXT.1.1 transport.
    private static final String BEGIN_STRING = "FIXT.1.1";

    /// `ApplVerID (1128)` enum value for FIX 5.0 SP2.
    private static final String APPL_VER_ID_FIX50SP2 = "9";

    private static final String MINIMAL_DICT_XML =
            "<fix type=\"FIXT\" major=\"1\" minor=\"1\">"
                    + "<header></header>"
                    + "<messages></messages>"
                    + "<trailer></trailer>"
                    + "<components></components>"
                    + "<fields></fields>"
                    + "</fix>";

    /// Creates the plugin. Invoked by the SPI `ServiceLoader`.
    public Fix50Sp2StandardPlugin() {
    }

    @Override
    public PluginManifest manifest() {
        return new PluginManifest(
                FORMAT_ID, SCHEMA_VERSION, BEGIN_STRING,
                Optional.empty(), Optional.of(APPL_VER_ID_FIX50SP2), DEFAULT_MAX_BODY_BYTES);
    }

    @Override
    public InputStream dictionarySource() {
        final InputStream stream = getClass().getClassLoader().getResourceAsStream("FIX50SP2.xml");
        if (stream != null) {
            return stream;
        }
        return new ByteArrayInputStream(MINIMAL_DICT_XML.getBytes(StandardCharsets.UTF_8));
    }

    /// T-0175 / T-0177 — encodes the FIX 5.0 SP2 `ApplicationMessageRequestAck
    /// (35=BX)` body that acknowledges a `35=BW` REPLAY-recovery request, written
    /// into `outBuf` starting at `outOffset`.
    ///
    /// **Wire shape** (body only — the platform `MdArtioFixFramer` prepends the
    /// FIXT.1.1 session header and the `9=`/`10=` framing):
    ///
    /// ```
    /// 35=BX <SOH> 1346=<ApplReqID> <SOH> 1347=0 <SOH> 1348=<ApplResponseType> <SOH>
    ///       1351=1 <SOH> 1355=<RefApplID> <SOH> 1182=<ApplBegSeqNum> <SOH> 1183=<ApplEndSeqNum> <SOH>
    /// ```
    ///
    /// `ApplReqType (1347) = 0` (retransmission of indexed application messages);
    /// `ApplResponseType (1348)` is [#APPL_RESPONSE_TYPE_REQUEST_PROCEEDING] when
    /// the retained `35=X` re-stream follows, or [#APPL_RESPONSE_TYPE_NO_DATA]
    /// when there is nothing to replay. The `NoApplIDs (1351)` group echoes the
    /// requested stream (`RefApplID (1355)` = the instrument Symbol, per ADR-035)
    /// and range. 5.0-only message, owned by this plugin per ADR-034 §1a.
    /// `static` + allocation-free so the inbound poll thread can frame the ack.
    ///
    /// @param applReqId          `ApplReqID (1346)` value bytes (US-ASCII)
    /// @param applReqIdOffset    start offset within `applReqId`
    /// @param applReqIdLength    valid bytes in `applReqId`
    /// @param refApplId          `RefApplID (1355)` value bytes (the Symbol)
    /// @param refApplIdOffset    start offset within `refApplId`
    /// @param refApplIdLength    valid bytes in `refApplId`
    /// @param applBegSeqNum      `ApplBegSeqNum (1182)` — first `RptSeq` of the range
    /// @param applEndSeqNum      `ApplEndSeqNum (1183)` — last `RptSeq` of the range
    /// @param applResponseType   `ApplResponseType (1348)` value (0–9)
    /// @param outBuf             destination body buffer
    /// @param outOffset          start offset within `outBuf`
    /// @return the encoded body length in bytes
    public static int encodeApplicationMessageRequestAck(
            final byte[] applReqId, final int applReqIdOffset, final int applReqIdLength,
            final byte[] refApplId, final int refApplIdOffset, final int refApplIdLength,
            final long applBegSeqNum, final long applEndSeqNum,
            final int applResponseType, final byte[] outBuf, final int outOffset) {
        if (applResponseType < 0 || applResponseType > 9) {
            throw new IllegalArgumentException("applResponseType out of range: " + applResponseType);
        }
        int pos = outOffset;
        pos = putField(outBuf, pos, MSG_TYPE_APPL_MSG_REQ_ACK);
        pos = putTagValue(outBuf, pos, TAG_APPL_REQ_ID, applReqId, applReqIdOffset, applReqIdLength);
        pos = putField(outBuf, pos, TAG_APPL_REQ_TYPE_RETRANSMIT);
        System.arraycopy(TAG_APPL_RESPONSE_TYPE, 0, outBuf, pos, TAG_APPL_RESPONSE_TYPE.length);
        pos += TAG_APPL_RESPONSE_TYPE.length;
        outBuf[pos++] = (byte) ('0' + applResponseType);
        outBuf[pos++] = SOH;
        // NoApplIDs(1351)=1 group: { RefApplID(1355), ApplBegSeqNum(1182), ApplEndSeqNum(1183) }.
        pos = putField(outBuf, pos, TAG_NO_APPL_IDS_ONE);
        pos = putTagValue(outBuf, pos, TAG_REF_APPL_ID, refApplId, refApplIdOffset, refApplIdLength);
        pos = putTagLong(outBuf, pos, TAG_APPL_BEG_SEQ_NUM, applBegSeqNum);
        pos = putTagLong(outBuf, pos, TAG_APPL_END_SEQ_NUM, applEndSeqNum);
        return pos - outOffset;
    }

    /// T-0177 — encodes a FIX 5.0 SP2 `ApplicationMessageReport (35=BY)` body
    /// reporting that a `35=BW` retransmission completed up to `applLastSeqNum`.
    ///
    /// **Wire shape** (body only — the platform `MdArtioFixFramer` prepends the
    /// FIXT.1.1 session header and the `9=`/`10=` framing):
    ///
    /// ```
    /// 35=BY <SOH> 1356=<ApplReportID> <SOH> 1426=3 <SOH>
    ///       1351=1 <SOH> 1355=<RefApplID> <SOH> 1357=<ApplLastSeqNum> <SOH>
    /// ```
    ///
    /// `ApplReportType (1426) = 3` (ApplLastSeqNum); the `NoApplIDs (1351)` group
    /// carries `RefApplID (1355)` (= the instrument Symbol) and `ApplLastSeqNum
    /// (1357)` (the last `RptSeq` retransmitted). 5.0-only message, owned by this
    /// plugin per ADR-034 §1a / ADR-035. `static` + allocation-free.
    ///
    /// @param applReportId        `ApplReportID (1356)` value bytes (US-ASCII)
    /// @param applReportIdOffset  start offset within `applReportId`
    /// @param applReportIdLength  valid bytes in `applReportId`
    /// @param refApplId           `RefApplID (1355)` value bytes (the Symbol)
    /// @param refApplIdOffset     start offset within `refApplId`
    /// @param refApplIdLength     valid bytes in `refApplId`
    /// @param applLastSeqNum      `ApplLastSeqNum (1357)` — last retransmitted `RptSeq`
    /// @param outBuf              destination body buffer
    /// @param outOffset           start offset within `outBuf`
    /// @return the encoded body length in bytes
    public static int encodeApplicationMessageReport(
            final byte[] applReportId, final int applReportIdOffset, final int applReportIdLength,
            final byte[] refApplId, final int refApplIdOffset, final int refApplIdLength,
            final long applLastSeqNum, final byte[] outBuf, final int outOffset) {
        int pos = outOffset;
        pos = putField(outBuf, pos, MSG_TYPE_APPL_MSG_REPORT);
        pos = putTagValue(outBuf, pos, TAG_APPL_REPORT_ID,
                applReportId, applReportIdOffset, applReportIdLength);
        pos = putField(outBuf, pos, TAG_APPL_REPORT_TYPE_LAST_SEQ_NUM);
        pos = putField(outBuf, pos, TAG_NO_APPL_IDS_ONE);
        pos = putTagValue(outBuf, pos, TAG_REF_APPL_ID, refApplId, refApplIdOffset, refApplIdLength);
        pos = putTagLong(outBuf, pos, TAG_APPL_LAST_SEQ_NUM, applLastSeqNum);
        return pos - outOffset;
    }

    /// Copies `field` then a trailing `SOH`; returns the advanced position.
    private static int putField(final byte[] outBuf, final int pos, final byte[] field) {
        System.arraycopy(field, 0, outBuf, pos, field.length);
        final int next = pos + field.length;
        outBuf[next] = SOH;
        return next + 1;
    }

    /// Writes `<tagPrefix><value><SOH>`; returns the advanced position.
    private static int putTagValue(final byte[] outBuf, final int posIn, final byte[] tagPrefix,
                                   final byte[] value, final int valueOffset, final int valueLength) {
        int pos = posIn;
        System.arraycopy(tagPrefix, 0, outBuf, pos, tagPrefix.length);
        pos += tagPrefix.length;
        System.arraycopy(value, valueOffset, outBuf, pos, valueLength);
        pos += valueLength;
        outBuf[pos++] = SOH;
        return pos;
    }

    /// Writes `<tagPrefix><value-as-ascii-decimal><SOH>`; returns the advanced position.
    private static int putTagLong(final byte[] outBuf, final int posIn, final byte[] tagPrefix,
                                  final long value) {
        int pos = posIn;
        System.arraycopy(tagPrefix, 0, outBuf, pos, tagPrefix.length);
        pos += tagPrefix.length;
        pos = writeLongAscii(outBuf, pos, value);
        outBuf[pos++] = SOH;
        return pos;
    }

    /// Writes a non-negative `long` as ASCII decimal digits; returns the advanced
    /// position. (Sequence numbers are always non-negative.)
    private static int writeLongAscii(final byte[] outBuf, final int pos, final long value) {
        if (value == 0L) {
            outBuf[pos] = (byte) '0';
            return pos + 1;
        }
        int digits = 0;
        for (long v = value; v > 0L; v /= 10L) {
            digits++;
        }
        int p = pos + digits;
        for (long v = value; v > 0L; v /= 10L) {
            outBuf[--p] = (byte) ('0' + (int) (v % 10L));
        }
        return pos + digits;
    }
}
