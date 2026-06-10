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
}
