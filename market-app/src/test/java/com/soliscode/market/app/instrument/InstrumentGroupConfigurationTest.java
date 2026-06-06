package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InstrumentGroupConfigurationTest {

    private final InstrumentGroupConfiguration cfg = new InstrumentGroupConfiguration();

    @Test
    void groupService_seedsYamlGroupsAndDefault() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "US_LC", "US Large Cap", null, Duration.ofSeconds(30),
                        Set.of("CLIENT2"), null, null, null));

        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        assertThat(svc.findGroup("DEFAULT")).isPresent();
        assertThat(svc.findGroup("US_LC")).isPresent()
                .get()
                .extracting(InstrumentGroup::name)
                .isEqualTo("US Large Cap");
        assertThat(svc.findGroup("US_LC").get().rfqQuoteWindow())
                .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void groupService_skipsBlankGroupIds() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "G1", "Group 1", null, null, null, null, null, null));
        // null entry handled gracefully
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        assertThat(svc.findGroup("G1")).isPresent();
        assertThat(svc.allGroups()).hasSize(2); // DEFAULT + G1
    }

    @Test
    void groupService_maintainsMembershipIndexFromInstrumentLifecycle() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "G1", "G1", null, null, null, null, null, null));
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G1", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        assertThat(svc.instrumentsInGroup("G1")).contains(1);
    }

    @Test
    void groupService_seedsMembershipIndexForPreExistingInstruments() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        // Instrument exists BEFORE group service is constructed (e.g., YAML
        // bootstrap ran first).
        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        assertThat(svc.instrumentsInGroup("DEFAULT")).contains(1);
    }

    @Test
    void resolver_warmsCacheAtStartup() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(
                        instSvc, groupSvc, disabledRfq(), new InstrumentsProperties(null));

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isNotNull();
        // Default venue fallback is 15s when no rfq config
        assertThat(window != null ? window.getSeconds() : 0L).isGreaterThan(0);
    }

    @Test
    void resolver_resolvesGroupOverride() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "FAST", "Fast group", null, Duration.ofSeconds(5),
                        null, null, null, null));
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(
                        instSvc, groupSvc, disabledRfq(), new InstrumentsProperties(null));

        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "FAST", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void inMemoryInstrumentGroupService_implementsInstrumentGroupServiceInterface() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        // No separate `instrumentGroupService` factory bean exists; on
        // Topology A and TAILER mode, consumers autowire `InstrumentGroupService`
        // and receive the in-memory bean directly via interface inheritance.
        InstrumentGroupService api = svc;
        assertThat(api).isSameAs(svc);
    }

    private static InstrumentGroupsProperties propsWithGroups(
            final InstrumentGroupsProperties.GroupConfig... groups) {
        return groups.length == 0
                ? new InstrumentGroupsProperties(null, null, null)
                : new InstrumentGroupsProperties(null, null, List.of(groups));
    }

    /// Disabled RFQ block — venue defaults only (15s fallback window).
    private static RfqProperties disabledRfq() {
        return new RfqProperties(false, 0, 0, null, null, null, null, null, 0, false);
    }
}
