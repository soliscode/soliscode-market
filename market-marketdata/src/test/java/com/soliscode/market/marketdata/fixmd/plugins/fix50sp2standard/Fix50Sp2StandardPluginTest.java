package com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard;

import java.util.Arrays;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0034 — verifies the FIX 5.0 SP2 plugin's FIXT.1.1 identity and that it
/// shares the version-stable MD body encoding with the FIX 4.4 plugin: the
/// `35=W` / `35=X` body bytes are byte-identical (the version difference is
/// header-only, owned by the framer).
final class Fix50Sp2StandardPluginTest {

    @Test
    void manifestReportsFixt11AndFix50Sp2ApplVerId() {
        final Fix50Sp2StandardPlugin plugin = new Fix50Sp2StandardPlugin();
        assertThat(plugin.manifest().formatId()).isEqualTo("fix.5.0sp2.standard");
        assertThat(plugin.manifest().beginString()).isEqualTo("FIXT.1.1");
        assertThat(plugin.manifest().applVerId()).contains("9"); // FIX.5.0SP2
        assertThat(plugin.manifest().extendsBase()).isEmpty();
    }

    @Test
    void snapshotBodyIsByteIdenticalToFix44() {
        final SnapshotEvent snap = snapshot();
        final byte[] v44 = new byte[2048];
        final byte[] v50 = new byte[2048];
        final int n44 = new Fix44StandardPlugin().encodeSnapshotFullRefreshBody(snap, v44, 0);
        final int n50 = new Fix50Sp2StandardPlugin().encodeSnapshotFullRefreshBody(snap, v50, 0);
        assertThat(n50).isEqualTo(n44);
        assertThat(Arrays.copyOf(v50, n50)).isEqualTo(Arrays.copyOf(v44, n44));
    }

    @Test
    void incrementalBodyIsByteIdenticalToFix44() {
        final IncrementalRefreshEvent inc = incremental();
        final byte[] v44 = new byte[2048];
        final byte[] v50 = new byte[2048];
        final int n44 = new Fix44StandardPlugin().encodeIncrementalRefreshBody(inc, v44, 0);
        final int n50 = new Fix50Sp2StandardPlugin().encodeIncrementalRefreshBody(inc, v50, 0);
        assertThat(n50).isEqualTo(n44);
        assertThat(Arrays.copyOf(v50, n50)).isEqualTo(Arrays.copyOf(v44, n44));
        // And the splice offset (for 262=<mdReqId>) matches too.
        final Fix44StandardPlugin p44 = new Fix44StandardPlugin();
        final Fix50Sp2StandardPlugin p50 = new Fix50Sp2StandardPlugin();
        p44.encodeIncrementalRefreshBody(inc, v44, 0);
        p50.encodeIncrementalRefreshBody(inc, v50, 0);
        assertThat(p50.lastMdReqIdSpliceOffset()).isEqualTo(p44.lastMdReqIdSpliceOffset());
    }

    private static SnapshotEvent snapshot() {
        final BookChanged depth = new BookChanged() {
            @Override public long sequenceNumber() { return 7L; }
            @Override public int instrumentId() { return 42; }
            @Override public int bidLevelCount() { return 1; }
            @Override public int askLevelCount() { return 1; }
            @Override public long bidPrice(final int level) { return 99_5000L; }
            @Override public long bidQuantity(final int level) { return 10L; }
            @Override public long askPrice(final int level) { return 100_5000L; }
            @Override public long askQuantity(final int level) { return 8L; }
        };
        return new SnapshotEvent() {
            @Override public int instrumentId() { return 42; }
            @Override public CharSequence symbol() { return "INST-42"; }
            @Override public long rptSeq() { return 7L; }
            @Override public BookChanged depth() { return depth; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static IncrementalRefreshEvent incremental() {
        final BookDelta delta = new BookDelta() {
            @Override public long sequenceNumber() { return 8L; }
            @Override public int instrumentId() { return 42; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int i) { return 0; }
            @Override public int updateAction(final int i) { return 0; }
            @Override public long price(final int i) { return 100_5000L; }
            @Override public long quantity(final int i) { return 50L; }
            @Override public int orderCount(final int i) { return 0; }
        };
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return 42; }
            @Override public CharSequence symbol() { return "INST-42"; }
            @Override public long rptSeq() { return 8L; }
            @Override public BookDelta delta() { return delta; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }
}
