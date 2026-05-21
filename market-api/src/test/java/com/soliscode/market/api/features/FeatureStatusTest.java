package com.soliscode.market.api.features;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@Tag("unit")
class FeatureStatusTest {

    @Test
    void implemented_returnsCanonicalSingleton() {
        assertThat(FeatureStatus.implemented()).isSameAs(FeatureStatus.implemented());
        assertThat(FeatureStatus.implemented().isImplemented()).isTrue();
    }

    @Test
    void unimplemented_carriesTaskId() {
        FeatureStatus s = FeatureStatus.unimplemented("T-0029");
        assertThat(s).isInstanceOf(FeatureStatus.Unimplemented.class);
        assertThat(((FeatureStatus.Unimplemented) s).taskId()).isEqualTo("T-0029");
        assertThat(s.isImplemented()).isFalse();
    }

    @Test
    void unimplemented_rejectsBlankTaskId() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FeatureStatus.unimplemented(""));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FeatureStatus.unimplemented("   "));
    }

    @Test
    void unimplementedRecord_directConstructorAlsoValidates() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new FeatureStatus.Unimplemented(""));
    }

    @Test
    void implementedSingleton_isShared() {
        // Two calls return identical instance — confirms IMPLEMENTED is reused.
        assertThat(FeatureStatus.implemented()).isSameAs(FeatureStatus.implemented());
    }
}
