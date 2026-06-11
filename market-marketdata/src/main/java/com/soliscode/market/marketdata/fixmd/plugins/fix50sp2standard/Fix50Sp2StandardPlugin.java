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
    /// `ApplReqID (1346)` tag prefix — echoes the request's correlation id.
    private static final byte[] TAG_APPL_REQ_ID = "1346=".getBytes(StandardCharsets.US_ASCII);
    /// `ApplReqType (1347) = 0` — retransmission of indexed application messages.
    private static final byte[] TAG_APPL_REQ_TYPE_RETRANSMIT =
            "1347=0".getBytes(StandardCharsets.US_ASCII);
    /// `ApplResponseType (1348)` tag prefix.
    private static final byte[] TAG_APPL_RESPONSE_TYPE = "1348=".getBytes(StandardCharsets.US_ASCII);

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

    /// T-0175 — encodes the FIX 5.0 `ApplicationMessageRequestAck (35=BX)` body
    /// that acknowledges a `35=BW` REPLAY-recovery request, written into `outBuf`
    /// starting at `outOffset`.
    ///
    /// **Wire shape** (body only — the platform `MdArtioFixFramer` prepends the
    /// FIXT.1.1 session header and the `9=`/`10=` framing):
    ///
    /// ```
    /// 35=BX <SOH> 1346=<ApplReqID> <SOH> 1347=0 <SOH> 1348=<ApplResponseType> <SOH>
    /// ```
    ///
    /// `ApplReqType (1347) = 0` (retransmission of indexed application messages);
    /// `ApplResponseType (1348)` is [#APPL_RESPONSE_TYPE_REQUEST_PROCEEDING] when
    /// the retained `35=X` re-stream follows, or [#APPL_RESPONSE_TYPE_NO_DATA]
    /// when there is nothing to replay. This is a 5.0-only message, owned by this
    /// plugin per ADR-034 §1a. `static` + allocation-free so the inbound poll
    /// thread can frame the ack without an instance lookup.
    ///
    /// @param applReqId          `ApplReqID (1346)` value bytes (US-ASCII)
    /// @param applReqIdOffset    start offset within `applReqId`
    /// @param applReqIdLength    valid bytes in `applReqId`
    /// @param applResponseType   `ApplResponseType (1348)` value (0–9)
    /// @param outBuf             destination body buffer
    /// @param outOffset          start offset within `outBuf`
    /// @return the encoded body length in bytes
    public static int encodeApplicationMessageRequestAck(
            final byte[] applReqId, final int applReqIdOffset, final int applReqIdLength,
            final int applResponseType, final byte[] outBuf, final int outOffset) {
        if (applResponseType < 0 || applResponseType > 9) {
            throw new IllegalArgumentException("applResponseType out of range: " + applResponseType);
        }
        int pos = outOffset;
        pos = putField(outBuf, pos, MSG_TYPE_APPL_MSG_REQ_ACK);
        System.arraycopy(TAG_APPL_REQ_ID, 0, outBuf, pos, TAG_APPL_REQ_ID.length);
        pos += TAG_APPL_REQ_ID.length;
        System.arraycopy(applReqId, applReqIdOffset, outBuf, pos, applReqIdLength);
        pos += applReqIdLength;
        outBuf[pos++] = SOH;
        pos = putField(outBuf, pos, TAG_APPL_REQ_TYPE_RETRANSMIT);
        System.arraycopy(TAG_APPL_RESPONSE_TYPE, 0, outBuf, pos, TAG_APPL_RESPONSE_TYPE.length);
        pos += TAG_APPL_RESPONSE_TYPE.length;
        outBuf[pos++] = (byte) ('0' + applResponseType);
        outBuf[pos++] = SOH;
        return pos - outOffset;
    }

    /// Copies `field` then a trailing `SOH`; returns the advanced position.
    private static int putField(final byte[] outBuf, final int pos, final byte[] field) {
        System.arraycopy(field, 0, outBuf, pos, field.length);
        final int next = pos + field.length;
        outBuf[next] = SOH;
        return next + 1;
    }
}
