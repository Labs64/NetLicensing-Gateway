package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.labs64.netlicensing.gateway.licensing.Account;

class AccountsTest {

    private static Accounts accounts(final GatewayProperties.Source source) {
        return new Accounts(new GatewayProperties(new GatewayProperties.Netlicensing("http://global", "key"), null,
                Map.of("demo", source), null));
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
        assertThatThrownBy(() -> new Accounts(new GatewayProperties(null, null, null, null)).of("demo"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aSourceWithoutAnyKeyIsNotConfigured() {
        final Accounts accounts = new Accounts(new GatewayProperties(
                new GatewayProperties.Netlicensing("http://global", ""), null,
                Map.of("demo", source("", "P1", null, null)), null));

        assertThatThrownBy(() -> accounts.of("demo")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sourcesWithTheSameUrlMayShareLicensesWhateverTheirKeys() {
        final Accounts accounts = accounts(Map.of("a", source("s", "P1", null, null),
                "sameUrl", source("s", "P1", "own", "http://global/"),
                "otherUrl", source("s", "P1", null, "http://own")));

        assertThat(accounts.mayShareLicenses("a", "a")).isTrue();
        assertThat(accounts.mayShareLicenses("a", "sameUrl")).isTrue();
        assertThat(accounts.mayShareLicenses("a", "otherUrl")).isFalse();
        assertThat(accounts.mayShareLicenses("a", "gone")).as("nobody knows").isTrue();
    }

    @ParameterizedTest
    @CsvSource({ "https://nlic.test/core,https://NLIC.Test/core,true",
            "https://nlic.test/core,HTTPS://nlic.test/core,true",
            "https://nlic.test/core,https://nlic.test:443/core,true",
            "http://nlic.test,http://nlic.test:80/,true",
            "http://my_nlic:8080/core,HTTP://My_Nlic:8080/core,true",
            "https://nlic.test/core,https://nlic.test/Core,false",
            "https://nlic.test/core,https://nlic.test:80/core,false",
            "https://nlic.test/core,https://nlic.test:8443/core,false",
            "https://nlic.test/core,http://nlic.test/core,false" })
    void theSameServerIsRecognisedHoweverItsUrlIsWritten(final String url, final String other, final boolean same) {
        final Accounts accounts = accounts(Map.of("a", source("s", "P1", null, url),
                "b", source("s", "P1", null, other)));

        assertThat(accounts.mayShareLicenses("a", "b")).isEqualTo(same);
    }

    @Test
    void aSourceIsAloneIfNoOtherConfiguredOneMayShareItsLicenses() {
        final GatewayProperties.Source demo = source("s", "P1", null, null);

        assertThat(accounts(demo).isAlone("demo")).isTrue();
        assertThat(accounts(Map.of("demo", demo, "off", source(" ", " ", null, null),
                "elsewhere", source("s", "P1", null, "http://own"))).isAlone("demo")).isTrue();
        assertThat(accounts(Map.of("demo", demo, "on", source("s", "P1", "own", null))).isAlone("demo")).isFalse();
        // a source written in Java runs without a secret
        assertThat(accounts(Map.of("demo", demo, "java", source(null, "P1", null, null))).isAlone("demo")).isFalse();
        assertThat(accounts(Map.of("demo", demo, "keyed", source("s", null, null, null))).isAlone("demo")).isFalse();
    }

    @Test
    void theTemplateOfAProductComesFromTheProductMap() {
        final Accounts accounts = accounts(Map.of(
                "demo", new GatewayProperties.Source("s", "P1", "a=E1", List.of(), false, null, null),
                "java", new GatewayProperties.Source("s", "P1", null, List.of(), false, null, null),
                "own format", new GatewayProperties.Source("s", "P1", "a", List.of(), false, null, null)));

        assertThat(accounts.template("demo", "a")).contains("E1");
        assertThat(accounts.template("demo", "b")).isEmpty();
        assertThat(accounts.template("java", "a")).isEmpty();
        assertThat(accounts.template("own format", "a")).isEmpty();
        assertThat(accounts.template("gone", "a")).isEmpty();
    }

    private static Accounts accounts(final Map<String, GatewayProperties.Source> sources) {
        return new Accounts(new GatewayProperties(new GatewayProperties.Netlicensing("http://global", "key"), null,
                sources, null));
    }
}
