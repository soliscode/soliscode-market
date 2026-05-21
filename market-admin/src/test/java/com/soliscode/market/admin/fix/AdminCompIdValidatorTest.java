package com.soliscode.market.admin.fix;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminProperties;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminCompIdValidatorTest {

    @Test
    void should_authorizeConfiguredPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("ADMIN", "MARKET")).isTrue();
    }

    @Test
    void should_rejectUnauthorizedPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("UNKNOWN", "MARKET")).isFalse();
    }

    @Test
    void should_rejectReversedPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("MARKET", "ADMIN")).isFalse();
    }

    @Test
    void should_supportMultipleAuthorizedPairs() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN1", "MARKET"),
            new AdminProperties.AuthorizedCompId("ADMIN2", "MARKET")
        ));
        assertThat(validator.isAuthorized("ADMIN1", "MARKET")).isTrue();
        assertThat(validator.isAuthorized("ADMIN2", "MARKET")).isTrue();
        assertThat(validator.isAuthorized("ADMIN3", "MARKET")).isFalse();
    }

    @Test
    void should_handleEmptyAuthorizedList() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of());
        assertThat(validator.isAuthorized("ADMIN", "MARKET")).isFalse();
    }
}
