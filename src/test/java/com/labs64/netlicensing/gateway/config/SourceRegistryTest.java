package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.MappingException;

class SourceRegistryTest {

    private static final String BUILTIN = "classpath*:mappings/builtin/*.yaml";

    private static GatewayProperties properties(final String dir, final String apiKey,
            final GatewayProperties.Source demo) {
        return new GatewayProperties(new GatewayProperties.Netlicensing("http://nlic", apiKey), dir,
                Map.of("demo", demo), null);
    }

    private static GatewayProperties.Source source(final String secret, final String productNumber) {
        return new GatewayProperties.Source(secret, productNumber, "a=E1, b/c=E2", List.of("free"), false, null, null);
    }

    @Test
    void sourceWithoutSecretIsDisabled() {
        final SourceRegistry registry = new SourceRegistry(properties(null, "key", source("", "P1")), BUILTIN);

        assertThat(registry.find("demo")).isEmpty();
        assertThat(registry.find("nope")).isEmpty();
    }

    @Test
    void enabledSourceUsesGlobalAccountAndParsesProducts() {
        final SourceRuntime demo = new SourceRegistry(properties("", "key", source("s", "P1")), BUILTIN)
                .find("demo").orElseThrow();

        assertThat(demo.account()).isEqualTo(new Account("http://nlic", "key"));
        assertThat(demo.products()).containsExactly(Map.entry("a", "E1"), Map.entry("b/c", "E2"));
        assertThat(demo.ignoredProducts()).containsExactly("free");
        assertThat(demo.config()).containsOnlyKeys("products", "productIds", "acceptTestEvents", "productNumber");
    }

    @Test
    void enabledSourceWithoutProductNumberOrApiKeyStopsStartup() {
        assertThatThrownBy(() -> new SourceRegistry(properties(null, "key", source("s", "")), BUILTIN))
                .hasMessageContaining("product-number");
        assertThatThrownBy(() -> new SourceRegistry(properties(null, "", source("s", "P1")), BUILTIN))
                .hasMessageContaining("api-key");
    }

    @Test
    void namesTheSourcesThatHaveASecretButNoMapping() {
        final SourceRegistry registry = new SourceRegistry(properties(null, "key", source("s", "")),
                "classpath*:mappings/none/*.yaml");

        assertThat(registry.withoutMapping()).containsExactly("demo");
        assertThat(registry.enabled()).isEmpty();
        assertThat(new SourceRegistry(properties(null, "key", source("s", "P1")), BUILTIN).withoutMapping())
                .isEmpty();
    }

    @Test
    void malformedProductsStopStartup() {
        final GatewayProperties.Source bad = new GatewayProperties.Source("s", "P1", "a", List.of(), false, null, null);

        assertThatThrownBy(() -> new SourceRegistry(properties(null, "key", bad), BUILTIN))
                .hasMessageContaining("products");
    }

    @Test
    void aWhsecSecretThatIsNotBase64StopsStartupWithoutShowingIt() {
        final String signed = "classpath*:sources/shop.yaml";
        final GatewayProperties bad = new GatewayProperties(new GatewayProperties.Netlicensing("http://nlic", "key"),
                null, Map.of("shop", source("whsec_not base64!", "P1")), null);

        assertThatThrownBy(() -> new SourceRegistry(bad, signed)).hasMessageContaining("source 'shop'")
                .hasMessageContaining("base64").satisfies(e -> assertThat(e.toString()).doesNotContain("whsec_not"));
    }

    @Test
    void shippedShopAndBillingAreOffWhileTheirSecretIsBlank() {
        final SourceRegistry registry = new SourceRegistry(new GatewayProperties(
                new GatewayProperties.Netlicensing("http://nlic", "key"), null,
                Map.of("shop", source("", ""), "billing", source("whsec_c2VjcmV0", "P1")), null),
                "classpath*:sources/*.yaml");

        assertThat(registry.find("shop")).isEmpty();
        assertThat(registry.find("billing")).isPresent();
    }

    @Test
    void externalDirOverridesBuiltin() {
        final SourceRuntime demo = new SourceRegistry(
                properties("src/test/resources/mappings/external", "key", source("s", "P1")), BUILTIN)
                .find("demo").orElseThrow();

        assertThat(demo.mapping().verify().header()).isEqualTo("X-External");
    }

    @Test
    void targetFilesInTheSameDirectoryAreLeftAlone(@TempDir final Path directory) throws Exception {
        Files.writeString(directory.resolve("demo.yaml"),
                Files.readString(Path.of("src/test/resources/mappings/external/demo.yaml")));
        Files.writeString(directory.resolve("mycrm.yaml"), "target: mycrm\non: {}\n");
        final GatewayProperties properties = properties(directory.toString(), "key", source("s", "P1"));

        assertThat(new SourceRegistry(properties, BUILTIN).find("demo").orElseThrow().mapping().verify().header())
                .isEqualTo("X-External");
    }

    @ParameterizedTest
    @ValueSource(strings = { "source: a\ntarget: b\n", "on: {}\n", "", "- a\n" })
    void aFileThatIsNotOneOfBothStopsStartup(final String yaml, @TempDir final Path directory) throws Exception {
        Files.writeString(directory.resolve("odd.yaml"), yaml);

        assertThatThrownBy(() -> new SourceRegistry(properties(directory.toString(), "key", source("s", "P1")),
                BUILTIN)).isInstanceOf(MappingException.class).hasMessageStartingWith("odd.yaml");
    }
}
