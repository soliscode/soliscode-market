package com.soliscode.market.transport.codec.sbe;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0309 (RQ-9, Feature 011 design "SBE, and readers a release behind"): a best-execution entry in
/// the RFQ event journal is an ordinary `RfqEvent` entry of type 15 followed by the record's body; it
/// round-trips whole at its caps, and a reader of release 0.1.29 reads its ordinary part and nothing
/// more.
@Tag("unit")
class RfqBestExecutionCodecTest {

    /// The longest entry release 0.1.29 read: its readers' buffers were this long.
    private static final int OLD_MAX_LENGTH = RfqEventCodec.PREFIX_LENGTH + RfqEventDecoder.BLOCK_LENGTH
            + RfqEventDecoder.textHeaderLength() + RfqEventCodec.MAX_TEXT_BYTES;

    private final RfqEventCodec codec = new RfqEventCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH + 64]);

    @Test
    void aRecordAtItsCaps_roundTrips_withEveryField_andALongTextIsCut() {
        String text = "t".repeat(RfqBestExecutionCodec.MAX_TEXT_BYTES + 500);
        RfqBestExecution in = BestExecutionFixtures.record(42L, RfqBestExecutionCodec.MAX_DEALERS,
                RfqBestExecutionCodec.MAX_QUOTES, text);

        int length = codec.encode(new RfqBestExecutionEvent(in), buffer, 16);
        RfqEvent out = codec.decode(buffer, 16);

        assertThat(length).isEqualTo(RfqEventCodec.MAX_LENGTH - RfqBestExecutionCodec.MAX_STRATEGY_BYTES
                + in.selectionStrategy().length());
        assertThat(out).isInstanceOf(RfqBestExecutionEvent.class);
        assertThat(out.eventType()).isEqualTo(RfqEvent.BEST_EXECUTION);
        assertThat(out.schemaVersion()).isEqualTo(RfqEventCodec.BEST_EXECUTION_VERSION);
        assertThat(out.rfqId()).isEqualTo(42L);
        assertThat(out.transactTimeMs()).isEqualTo(in.endTimeMs());
        RfqBestExecution record = ((RfqBestExecutionEvent) out).record();
        assertThat(record.endText()).isEqualTo(text.substring(0, RfqBestExecutionCodec.MAX_TEXT_BYTES));
        assertThat(record).usingRecursiveComparison().ignoringFields("endText").isEqualTo(in);
    }

    @Test
    void aSmallRecord_roundTrips_andNonAsciiIsWrittenAsAQuestionMark() {
        RfqBestExecution in = BestExecutionFixtures.record(7L, 3, 5, "Cancelled by requester é");

        codec.encode(new RfqBestExecutionEvent(in), buffer, 0);
        RfqBestExecution out = ((RfqBestExecutionEvent) codec.decode(buffer, 0)).record();

        assertThat(out.endText()).isEqualTo("Cancelled by requester ?");
        assertThat(out).usingRecursiveComparison().ignoringFields("endText").isEqualTo(in);
    }

    @Test
    void anEmptyRecord_roundTrips() {
        RfqBestExecution in = BestExecutionFixtures.record(8L, 0, 0, "");

        codec.encode(new RfqBestExecutionEvent(in), buffer, 0);

        assertThat(((RfqBestExecutionEvent) codec.decode(buffer, 0)).record()).isEqualTo(in);
    }

    @Test
    void moreThanTheCaps_isRefused() {
        RfqBestExecution quotes = BestExecutionFixtures.record(1L, 1, RfqBestExecutionCodec.MAX_QUOTES + 1, "");
        RfqBestExecution dealers = BestExecutionFixtures.record(1L, RfqBestExecutionCodec.MAX_DEALERS + 1, 1, "");

        assertThatThrownBy(() -> codec.encode(new RfqBestExecutionEvent(quotes), buffer, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new RfqBestExecutionEvent(dealers), buffer, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBestExecutionEventWithoutItsRecord_isRefused() {
        RfqEventCodec.Journaled bare = new RfqEventCodec.Journaled(RfqEvent.BEST_EXECUTION, 0, 0, 1L, 0L, 0, 0, 0L,
                0L, 0L, 0L, 0L, 0L, 0, 0L, 0, 0L, "", 0, 0L);

        assertThatThrownBy(() -> codec.encode(bare, buffer, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theEngineReusedView_isEncodedAsItIsAtAppend() {
        BestExecutionFixtures.MutableView view = new BestExecutionFixtures.MutableView(
                BestExecutionFixtures.record(3L, 2, 2, "first"));

        codec.encode(new BestExecutionFixtures.ReusedEvent(view), buffer, 0);
        view.change(4L, "second", 1L);

        RfqBestExecution out = ((RfqBestExecutionEvent) codec.decode(buffer, 0)).record();
        assertThat(out.rfqId()).isEqualTo(3L);
        assertThat(out.endText()).isEqualTo("first");
        assertThat(out.bidPrice(0)).isEqualTo(99_000_000_000L);
    }

    /// The schema version of each entry: its prefix's, and 9 for an entry without one.
    @Test
    void decodedEntries_carryTheSchemaVersionTheyWereWrittenUnder() {
        RfqEventCodec.Journaled ended = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 4, 1L, 0L, 3, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 6, 0L, "Expired", 0, 1_700_000_000_000L);

        codec.encode(ended, buffer, 0);
        assertThat(codec.decode(buffer, 0).schemaVersion()).isEqualTo(RfqEventCodec.BEST_EXECUTION_VERSION);

        // An entry release 0.1.29 wrote: the same bytes under version 10.
        buffer.putByte(1, (byte) 10);
        RfqEvent v10 = codec.decode(buffer, 0);
        assertThat(v10.schemaVersion()).isEqualTo(10);
        assertThat(v10.text()).isEqualTo("Expired");
        assertThat(v10.transactTimeMs()).isEqualTo(1_700_000_000_000L);

        UnsafeBuffer v9 = RfqCodecsTest.version9Entry(codec, ended);
        RfqEvent nine = codec.decode(v9, 0);
        assertThat(nine.schemaVersion()).isEqualTo(9);
        assertThat(nine.text()).isEqualTo("Expired");
    }

    /// A reader of release 0.1.29 (version 10): it reads the first [#OLD_MAX_LENGTH] bytes of the
    /// entry, as its Chronicle reader did, and decodes them its way (the block at the entry's version,
    /// then the text). It finds an ordinary event of type 15, nothing thrown.
    @Test
    void aReaderOfTheReleaseBefore_readsTheOrdinaryPart_type15_emptyText_noTarget() {
        RfqBestExecution in = BestExecutionFixtures.record(42L, RfqBestExecutionCodec.MAX_DEALERS,
                RfqBestExecutionCodec.MAX_QUOTES, "x".repeat(800));
        int length = codec.encode(new RfqBestExecutionEvent(in), buffer, 0);
        assertThat(length).isGreaterThan(OLD_MAX_LENGTH);
        byte[] oldRead = new byte[OLD_MAX_LENGTH];
        buffer.getBytes(0, oldRead, 0, Math.min(length, oldRead.length));

        UnsafeBuffer truncated = new UnsafeBuffer(oldRead);
        assertThat(truncated.getByte(0) & 0xFF).isEqualTo(RfqEventCodec.MARKER);
        int version = truncated.getByte(1) & 0xFF;
        RfqEventDecoder old = new RfqEventDecoder();
        old.wrap(truncated, RfqEventCodec.PREFIX_LENGTH, RfqEventDecoder.BLOCK_LENGTH, version);

        assertThat(old.eventType()).isEqualTo((short) RfqEvent.BEST_EXECUTION);
        assertThat(old.targetSessionId()).isZero();
        assertThat(old.participantId()).isZero();
        assertThat(old.status()).isZero();
        assertThat(old.tradeId()).isZero();
        assertThat(old.rfqId()).isEqualTo(42L);
        assertThat(old.instrumentId()).isEqualTo(in.instrumentId());
        assertThat(old.transactTimeMs()).isEqualTo(in.endTimeMs());
        assertThat(old.text()).isEmpty();
        assertThat(old.limit()).as("the ordinary part ends inside what the old reader read")
                .isLessThanOrEqualTo(OLD_MAX_LENGTH);
    }
}
