package com.labs64.netlicensing.gateway.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.mapping.MappingException;

@ExtendWith(OutputCaptureExtension.class)
class TargetsTest {

    private static final String URL = "https://crm.test/hook";

    @TempDir
    private Path directory;

    private final Map<String, GatewayProperties.Target> settings = new HashMap<>();

    private Targets targets(final ChangeTarget... beans) {
        return new Targets(new GatewayProperties(null, directory.toString(), null, settings), List.of(beans));
    }

    private void file(final String name, final String yaml) throws Exception {
        Files.writeString(directory.resolve(name), yaml);
    }

    private void set(final String name, final String url, final String secret) {
        settings.put(name, new GatewayProperties.Target(url, secret));
    }

    private static ChangeTarget bean(final String name) {
        return new ChangeTarget() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean wants(final Change change) {
                return true;
            }

            @Override
            public void deliver(final Change change) {
                // takes everything
            }
        };
    }

    @Test
    void aTargetIsOnOnceItHasAnAddressAndASecret() throws Exception {
        file("mycrm.yaml", TargetLoaderTest.MYCRM);
        set("webhook", "", "");
        assertThat(targets().all()).isEmpty();

        set("webhook", URL, "s");
        set("mycrm", URL, "s");

        assertThat(targets(bean("java")).all()).extracting(ChangeTarget::name)
                .containsExactlyInAnyOrder("webhook", "mycrm", "java");
        assertThat(targets().find("mycrm")).isPresent();
        assertThat(targets().find("java")).isEmpty();
    }

    @Test
    void theShippedWebhookSendsEveryChange() {
        set("webhook", URL, "s");
        final ChangeTarget webhook = targets().find("webhook").orElseThrow();

        assertThat(webhook.wants(TargetLoaderTest.created(Map.of()))).isTrue();
        assertThat(webhook.wants(TargetLoaderTest.deactivated())).isTrue();
        assertThat(webhook.wants(new Change("c", "attention.needed", 1, java.time.Instant.EPOCH, "shop", null, null,
                null, null, null, "unmapped product", "evt-1"))).isTrue();
    }

    @Test
    void settingsAreOptional() {
        assertThat(new Targets(new GatewayProperties(null, null, null, null), List.of()).all()).isEmpty();
    }

    @Test
    void onlyOneOfAddressAndSecretStopsTheStart() {
        set("webhook", URL, " ");
        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class)
                .hasMessage("target 'webhook' has a url but no secret");

        set("webhook", null, "s-secret");
        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class)
                .hasMessage("target 'webhook' has a secret but no url");
    }

    @ParameterizedTest
    @ValueSource(strings = { "crm.test/private", "/private", "ftp://crm.test/private", "https:///private",
            "https:private", "https://user:private@crm.test/", "https://private@crm.test/",
            "https://crm.test/a private", "http://my_private:80/", "http://crm.test:99999/private",
            "mailto:private@crm.test" })
    void anUnusableAddressStopsTheStartWithoutShowingIt(final String url) {
        set("webhook", url, "s");

        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class).hasNoCause()
                .hasMessageContaining("target 'webhook': url").hasMessageNotContaining("private")
                .hasMessageNotContaining("crm.test");
    }

    @Test
    void anUnusableSecretStopsTheStartWithoutShowingIt() throws Exception {
        set("webhook", URL, "whsec_private!");
        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class)
                .hasMessageContaining("target 'webhook': ").hasMessageContaining("base64")
                .hasMessageNotContaining("private");
        settings.clear();

        file("a.yaml", "target: a\nauth: { type: header, header: X-Key }\non: {}\n");
        for (final String secret : List.of("private\n", "priv\u00e4te", "private\u0001x")) {
            set("a", URL, secret);
            assertThatThrownBy(this::targets).as(secret).isInstanceOf(MappingException.class).hasNoCause()
                    .hasMessage("target 'a': the secret cannot be sent in a header");
        }
        set("a", URL, "whsec_no base64");
        assertThat(targets().find("a")).as("any text will do in a header").isPresent();
    }

    @Test
    void plainHttpWarnsOnceWithoutTheAddress(final CapturedOutput output) {
        set("webhook", "http://neighbour:8080/private", "s-private");

        targets();

        assertThat(output.getAll().lines().filter(line -> line.contains("WARN"))).singleElement().asString()
                .contains("target 'webhook'", "http").doesNotContain("neighbour");
        assertThat(output.getAll()).doesNotContain("private");
    }

    @Test
    void httpsDoesNotWarn(final CapturedOutput output) {
        set("webhook", URL, "s");
        targets();
        assertThat(output.getAll()).contains("webhook").doesNotContain("WARN", "crm.test");
    }

    @Test
    void settingsWithoutAFileNeedATargetWrittenInJava() {
        set("java", "scheme of its own", null);

        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class)
                .hasMessage("target 'java' has settings but no file");
        assertThat(targets(bean("java")).find("java")).isPresent();

        settings.clear();
        set("java", "", "");
        assertThat(targets().all()).as("blank settings mean nothing").isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "target: a, target 'a' is defined twice", "target: java, target 'java' is defined twice",
            "target: b, target 'java' is defined twice" })
    void aNameThatIsUsedTwiceStopsTheStart(final String second, final String expected) throws Exception {
        file("1.yaml", "target: a\non: {}\n");
        file("2.yaml", second + "\non: {}\n");
        // the files are not even in use
        final ChangeTarget[] beans = second.endsWith("b") ? new ChangeTarget[] { bean("java"), bean("java") }
                : new ChangeTarget[] { bean("java") };

        assertThatThrownBy(() -> targets(beans)).isInstanceOf(MappingException.class).hasMessageEndingWith(expected);
    }

    @Test
    void aFileOfTheDeploymentReplacesAShippedOne() throws Exception {
        file("own.yaml", "target: webhook\non: { license.created: {} }\n");
        set("webhook", URL, "s");

        assertThat(targets().find("webhook").orElseThrow().wants(TargetLoaderTest.deactivated())).isFalse();
    }

    @Test
    void sourceFilesInTheSameDirectoryAreLeftAlone() throws Exception {
        file("shop.yaml", Files.readString(Path.of("src/main/resources/sources/shop.yaml")));
        assertThat(targets().all()).isEmpty();

        file("odd.yaml", "source: a\ntarget: b\n");
        assertThatThrownBy(this::targets).isInstanceOf(MappingException.class)
                .hasMessage("odd.yaml: needs either source or target at the top level");
    }
}
