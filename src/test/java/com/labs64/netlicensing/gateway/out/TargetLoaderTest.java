package com.labs64.netlicensing.gateway.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;
import com.labs64.netlicensing.gateway.mapping.MappingException;

class TargetLoaderTest {

    /** The example of the design. */
    static final String MYCRM = """
            target: mycrm
            auth: standard-webhooks
            on:
              license.created:
                when: '"mycrm" in change.customerIds'
                send:
                  contact: change.customerIds["mycrm"]
                  license: change.license
                  product: change.product
            """;

    private final TargetLoader loader = new TargetLoader();

    static Change created(final Map<String, String> customerIds) {
        return new Change("c-1", "license.created", 1, Instant.parse("2026-12-25T10:00:00Z"), "shop", "acc-1",
                customerIds, "o1-pro-1", "pro", "E1", null, null);
    }

    static Change deactivated() {
        return new Change("c-2", "license.deactivated", 1, Instant.parse("2026-12-25T11:00:00Z"), "shop", "acc-1",
                Map.of("mycrm", "crm-77"), "o1-pro-1", "pro", "E1", "r-1", null);
    }

    @Test
    void loadsTheExample() {
        final TargetFile file = loader.load(MYCRM, "mycrm.yaml");

        assertThat(file.name()).isEqualTo("mycrm");
        assertThat(file.authHeader()).isNull();
        assertThat(file.wants(created(Map.of("mycrm", "crm-77")))).isTrue();
        assertThat(file.wants(created(Map.of("other", "1")))).isFalse();
        assertThat(file.wants(deactivated())).as("no rule").isFalse();
        assertThat(file.message(created(Map.of("mycrm", "crm-77")))).containsExactly(Map.entry("contact", "crm-77"),
                Map.entry("license", "o1-pro-1"), Map.entry("product", "pro"));
    }

    @Test
    void messagesAreSignedUnlessTheFileNamesAHeader() {
        assertThat(loader.load("target: a\non: {}\n", "a.yaml").authHeader()).isNull();
        assertThat(loader.load("target: a\nauth: { type: header, header: X-Key }\non: {}\n", "a.yaml").authHeader())
                .isEqualTo("X-Key");
    }

    @Test
    void withoutSendTheMessageIsTheWholeChange() {
        final TargetFile file = loader.load("target: a\non: { license.deactivated: {} }\n", "a.yaml");

        assertThat(file.wants(deactivated())).isTrue();
        assertThat(file.message(deactivated())).isEqualTo(deactivated().toMap());
    }

    @Test
    void valuesKeepTheirTypeAndNullIsLeftOut() {
        final TargetFile file = loader.load("""
                target: a
                on:
                  license.created:
                    send:
                      text: '"n " + change.license'
                      number: 1 + 1
                      fraction: '1.5'
                      flag: '!has(change.reason)'
                      list: '[change.product, null]'
                      map: '{"ids": change.customerIds}'
                      nothing: 'null'
                """, "a.yaml");

        assertThat(file.message(created(Map.of("mycrm", "crm-77")))).isEqualTo(Map.of("text", "n o1-pro-1",
                "number", 2L, "fraction", 1.5, "flag", true, "list", java.util.Arrays.asList("pro", null),
                "map", Map.of("ids", Map.of("mycrm", "crm-77"))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "change.nothing", "timestamp(change.at)", "1.0 / 0.0", "b\"x\"", "{1: 2}", "[b\"x\"]" })
    void aValueThatIsMissingOrNoJsonNamesFileAndLine(final String expression) {
        final TargetFile file = loader.load("target: a\non:\n  license.created:\n    send:\n      x: '"
                + expression + "'\n", "a.yaml");

        assertThatThrownBy(() -> file.message(created(Map.of()))).isInstanceOfSatisfying(ExpressionException.class,
                e -> assertThat(e.location()).isEqualTo("a.yaml:5"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            target: a\\non:\\n  license.renewed: {}                                | t.yaml:3: unknown change license.renewed
            target: a\\non: {}\\ncolour: red                                       | t.yaml:3: unknown key in target: [colour]
            target: a\\non: {}\\nurl: https://secret.test                          | t.yaml:3: unknown key in target: [url]
            target: a\\non:\\n  license.created:\\n    sent: {}                    | t.yaml:4: unknown key in license.created: [sent]
            target: a\\non:\\n  license.created:                                   | t.yaml:3: license.created must be a map
            target: a                                                              | t.yaml:1: missing on
            on: {}                                                                 | t.yaml:1: missing target
            target: My_CRM\\non: {}                                                | t.yaml:1: target must match
            target: a\\nauth: none\\non: {}                                        | t.yaml:2: 'none' is not one of
            target: a\\nauth: { type: token, header: X }\\non: {}                  | t.yaml:2: 'token' is not one of
            target: a\\nauth: { type: header }\\non: {}                            | t.yaml:2: missing header
            target: a\\nauth: { type: header, header: X, key: y }\\non: {}         | t.yaml:2: unknown key in auth: [key]
            target: a\\non:\\n  license.created:\\n    when: event.id              | t.yaml:4: invalid expression
            target: a\\non:\\n  license.created:\\n    send:\\n      x: 'change.(' | t.yaml:5: invalid expression
            """)
    void rejects(final String yaml, final String expected) {
        assertThatThrownBy(() -> loader.load(yaml.replace("\\n", "\n"), "t.yaml"))
                .isInstanceOf(MappingException.class).hasMessageStartingWith(expected)
                .hasMessageNotContaining("secret");
    }

    @ParameterizedTest
    @ValueSource(strings = { "Host", "content-length", "Connection", "Expect", "Upgrade", "Content-Type",
            "Transfer-Encoding", "Webhook-Id", "webhook-timestamp", "webhook-signature", "Proxy-Authorization",
            "X Key", "X-Key:", "''" })
    void rejectsAHeaderThatCannotCarryTheSecret(final String header) {
        assertThatThrownBy(() -> loader.load("target: a\nauth:\n  type: header\n  header: \"" + header.replace("''", "")
                + "\"\non: {}\n", "t.yaml")).isInstanceOf(MappingException.class)
                .hasMessageStartingWith("t.yaml:4: ").hasMessageContaining("cannot be used for the secret");
    }
}
