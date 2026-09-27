package com.soliscode.market.adminui;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebUiFeedSinkTest {

    private final WebUiFeedSink sink = new WebUiFeedSink(System.getLogger("test"));

    @Test
    void upsertDeleteClear_mapToRecordDeleteClear_forLiveSubscribers() {
        TestSupport.ViewListener listener = new TestSupport.ViewListener();
        sink.subscribe("orders", listener);

        sink.upsert("orders", "1", row(10L, 5L));
        sink.upsert("orders", "2", row(11L, 7L));
        sink.delete("orders", "1");
        sink.delete("orders", "missing");
        sink.clear("orders");

        assertThat(listener.deliveries()).containsExactly("record:1@10", "record:2@11", "delete:1", "clear");
        assertThat(listener.view()).isEmpty();
        assertThat(sink.rows("orders")).isEmpty();
    }

    @Test
    void aNewSubscriber_getsCurrentRowsFirst_thenLiveChanges() {
        sink.upsert("orders", "1", row(10L, 5L));
        sink.upsert("orders", "2", row(11L, 7L));
        sink.delete("orders", "1");

        TestSupport.ViewListener late = new TestSupport.ViewListener();
        sink.subscribe("orders", late);
        sink.upsert("orders", "3", row(12L, 9L));

        assertThat(late.deliveries()).containsExactly("record:2@11", "record:3@12");
        assertThat(late.view()).containsOnlyKeys(RecordKey.of("2"), RecordKey.of("3"));
        assertThat(sink.rows("orders")).isEqualTo(late.view());
    }

    @Test
    void closedSubscriptions_andClosedSinks_receiveNothingMore() {
        TestSupport.ViewListener listener = new TestSupport.ViewListener();
        Subscription subscription = sink.subscribe("orders", listener);
        subscription.close();
        subscription.close();
        sink.upsert("orders", "1", row(10L, 5L));
        assertThat(listener.deliveries()).isEmpty();

        TestSupport.ViewListener other = new TestSupport.ViewListener();
        sink.subscribe("orders", other);
        sink.closeAll();
        sink.closeAll();
        sink.upsert("orders", "2", row(11L, 5L));
        assertThat(other.deliveries()).containsExactly("record:1@10");
        assertThatThrownBy(() -> sink.subscribe("orders", new TestSupport.ViewListener()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aThrowingListener_doesNotStopDeliveryToOthers() {
        SubscriptionListener throwing = new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap patch) {
            }

            @Override
            public void onDelete(final RecordKey key) {
            }

            @Override
            public void onClear() {
            }
        };
        TestSupport.ViewListener healthy = new TestSupport.ViewListener();
        sink.subscribe("orders", throwing);
        sink.subscribe("orders", healthy);

        sink.upsert("orders", "1", row(10L, 5L));
        sink.upsert("orders", "2", row(11L, 5L));

        assertThat(healthy.deliveries()).containsExactly("record:1@10", "record:2@11");
    }

    @Test
    void rowsKeepEveryScalarType_eventStreamsAreDropped_andTheSinkNeverBackPressures() {
        FeedRow row = FeedRow.builder(1, 3L, 4L)
                .string("s", "x").int64("l", 5L).float64("d", 1.25).bool("b", true).build();
        FieldMap fields = WebUiFeedSink.toFieldMap(row);
        assertThat(fields.getString("s")).isEqualTo("x");
        assertThat(fields.getLong("l")).isEqualTo(5L);
        assertThat(fields.getDouble("d")).isEqualTo(1.25);
        assertThat(fields.getBool("b")).isTrue();
        assertThat(fields.getLong("srcSeq")).isEqualTo(3L);

        sink.append("trades", "k", row);
        assertThat(sink.droppedEvents()).isEqualTo(1L);
        assertThat(sink.canAccept()).isTrue();
        assertThat(sink.commit()).isTrue();
        assertThat(List.copyOf(sink.rows("never-written").keySet())).isEmpty();
    }

    private static FeedRow row(final long srcSeq, final long leaves) {
        return FeedRow.builder(1, srcSeq, 0L).int64("leaves", leaves).build();
    }
}
