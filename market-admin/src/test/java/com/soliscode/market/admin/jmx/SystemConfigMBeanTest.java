package com.soliscode.market.admin.jmx;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SystemConfigMBeanTest {

    private static final ConfigKey<Integer> INT_KEY = new ConfigKey<>(
            "test.int.key", Integer.class, 42,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private static final ConfigKey<Integer> INT_KEY2 = new ConfigKey<>(
            "test.int.key2", Integer.class, 7,
            Mutability.DEFERRED_TO_SCHEDULED_EVENT, TakesEffect.AT_SCHEDULED_EVENT,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    @SuppressWarnings("NullAway")
    private InMemorySystemConfigService configService;
    @SuppressWarnings("NullAway")
    private SystemConfigMBean mbean;

    @BeforeEach
    void setUp() {
        configService = new InMemorySystemConfigService(null, catalogOf(INT_KEY, INT_KEY2));
        mbean = new SystemConfigMBean(configService);
    }

    // ------------------------------------------------------------------
    // getCatalogSize
    // ------------------------------------------------------------------

    @Test
    void getCatalogSize_returnsNumberOfKeys() {
        assertThat(mbean.getCatalogSize()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // getConfigSnapshot
    // ------------------------------------------------------------------

    @Test
    void getConfigSnapshot_containsAllKeys() {
        String snapshot = mbean.getConfigSnapshot();

        assertThat(snapshot).contains("test.int.key=42");
        assertThat(snapshot).contains("test.int.key2=7");
    }

    @Test
    void getConfigSnapshot_isSortedAlphabetically() {
        String snapshot = mbean.getConfigSnapshot();

        assertThat(snapshot.indexOf("test.int.key=")).isLessThan(snapshot.indexOf("test.int.key2="));
    }

    @Test
    void getConfigSnapshot_includesMutability() {
        String snapshot = mbean.getConfigSnapshot();

        assertThat(snapshot).contains("[LIVE]");
        assertThat(snapshot).contains("[DEFERRED_TO_SCHEDULED_EVENT]");
    }

    // ------------------------------------------------------------------
    // getValue
    // ------------------------------------------------------------------

    @Test
    void getValue_knownKey_returnsCurrentValue() {
        String result = mbean.getValue("test.int.key");

        assertThat(result).isEqualTo("42");
    }

    @Test
    void getValue_unknownKey_returnsError() {
        String result = mbean.getValue("no.such.key");

        assertThat(result).startsWith("ERROR");
        assertThat(result).contains("unknown key");
    }

    // ------------------------------------------------------------------
    // setValue
    // ------------------------------------------------------------------

    @Test
    void setValue_success_returnsOk() {
        String result = mbean.setValue("test.int.key", "99", "test reason");

        assertThat(result).isEqualTo("OK");
        assertThat(configService.get(INT_KEY)).isEqualTo(99);
    }

    @Test
    void setValue_missingReason_returnsError() {
        String result = mbean.setValue("test.int.key", "99", "");

        assertThat(result).startsWith("ERROR").contains("reason");
    }

    @Test
    void setValue_nullReason_returnsError() {
        String result = mbean.setValue("test.int.key", "99", null);

        assertThat(result).startsWith("ERROR").contains("reason");
    }

    @Test
    void setValue_unknownKey_returnsError() {
        String result = mbean.setValue("no.such.key", "99", "reason");

        assertThat(result).startsWith("ERROR").contains("unknown key");
    }

    @Test
    void setValue_invalidValue_returnsError() {
        String result = mbean.setValue("test.int.key", "not-a-number", "reason");

        assertThat(result).startsWith("ERROR");
    }

    @Test
    void setValue_serviceException_returnsError() {
        SystemConfigService mockService = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(INT_KEY);
        Mockito.when(mockService.catalog()).thenReturn(catalog);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("rejected"));
        Mockito.when(mockService.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        SystemConfigMBean errorMbean = new SystemConfigMBean(mockService);

        String result = errorMbean.setValue("test.int.key", "1", "reason");

        assertThat(result).startsWith("ERROR");
    }

    // ------------------------------------------------------------------
    // resetValue
    // ------------------------------------------------------------------

    @Test
    void resetValue_success_returnsOk() {
        // First set to something other than default
        configService.set(INT_KEY, 99, new Principal("sys", java.util.Set.of(), null), "setup");
        String result = mbean.resetValue("test.int.key", "reset reason");

        assertThat(result).isEqualTo("OK");
    }

    @Test
    void resetValue_missingReason_returnsError() {
        String result = mbean.resetValue("test.int.key", "");

        assertThat(result).startsWith("ERROR").contains("reason");
    }

    @Test
    void resetValue_unknownKey_returnsError() {
        String result = mbean.resetValue("no.such.key", "reason");

        assertThat(result).startsWith("ERROR").contains("unknown key");
    }

    @Test
    void resetValue_serviceException_returnsError() {
        SystemConfigService mockService = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(INT_KEY);
        Mockito.when(mockService.catalog()).thenReturn(catalog);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("rejected"));
        Mockito.when(mockService.reset(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        SystemConfigMBean errorMbean = new SystemConfigMBean(mockService);

        String result = errorMbean.resetValue("test.int.key", "reason");

        assertThat(result).startsWith("ERROR");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static ConfigKeyCatalog catalogOf(final ConfigKey<?>... keys) {
        Map<String, ConfigKey<?>> map = new HashMap<>();
        for (ConfigKey<?> k : keys) {
            map.put(k.name(), k);
        }
        return new ConfigKeyCatalog() {
            @Override public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(map.get(name));
            }
            @Override public Collection<ConfigKey<?>> all() {
                return map.values();
            }
        };
    }
}
