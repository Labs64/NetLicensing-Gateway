package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.labs64.netlicensing.gateway.licensing.Account;

class AccountsTest {

    private static Accounts accounts(final GatewayProperties.Source source) {
        return new Accounts(new GatewayProperties(new GatewayProperties.Netlicensing("http://global", "key"), null,
                Map.of("demo", source)));
    }

    private static GatewayProperties.Source source(final String secret, final String productNumber,
            final String apiKey, final String baseUrl) {
        return new GatewayProperties.Source(secret, productNumber, "", List.of(), false, apiKey, baseUrl);
    }

    @Test
    void aSourceUsesItsOwnKeyAndUrlOrTheGlobalOnes() {
        assertThat(accounts(source("s", "P1", null, "")).of("demo")).isEqualTo(new Account("http://global", "key"));
        assertThat(accounts(source("s", "P1", "own", "http://own")).of("demo"))
                .isEqualTo(new Account("http://own", "own"));
        assertThat(accounts(source("s", "P1", "own", null)).of("demo"))
                .isEqualTo(new Account("http://global", "own"));
    }

    @Test
    void aProductNumberOrASecretMakesASourceConfigured() {
        assertThat(accounts(source("", "P1", null, null)).of("demo").apiKey()).isEqualTo("key");
        assertThat(accounts(source("s", null, null, null)).of("demo").apiKey()).isEqualTo("key");
    }

    @Test
    void aSourceWithBlankSettingsOrNoneIsNotConfigured() {
        assertThatThrownBy(() -> accounts(source("", " ", "own", null)).of("demo"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> accounts(source("s", "P1", null, null)).of("gone"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Accounts(new GatewayProperties(null, null, null)).of("demo"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aSourceWithoutAnyKeyIsNotConfigured() {
        final Accounts accounts = new Accounts(new GatewayProperties(
                new GatewayProperties.Netlicensing("http://global", ""), null,
                Map.of("demo", source("", "P1", null, null))));

        assertThatThrownBy(() -> accounts.of("demo")).isInstanceOf(IllegalStateException.class);
    }
}
