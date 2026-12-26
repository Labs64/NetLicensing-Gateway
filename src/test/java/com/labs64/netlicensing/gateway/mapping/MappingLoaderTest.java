package com.labs64.netlicensing.gateway.mapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class MappingLoaderTest {

    static final String HEAD = """
            source: demo
            verify: { type: token, header: X-T }
            events: { id: event.id, type: event.type }
            """;

    static final String FULL = """
            source: demo
            verify: { type: hmac-sha256, header: X-Sig, encoding: base64 }
            input: json
            events:
              each: body.events
              id: event.id
              type: event.type
              skip: "!config.acceptTestEvents"
            ack: processed-ids
            on:
              buy:
                - claim: { key: event.period, by: event.id, as: mine }
                  when: event.n > 1
                - licensee.ensure: { number: event.acc, alias: event.mail, properties: { a: event.id } }
                - forEach: event.items
                  as: item
                  requireMatch: true
                  do:
                    - license.create: { licensee: event.acc, number: item.id, product: item.p, quantity: item.q }
                    - license.deactivate: { number: item.id, product: item.p, units: item.q, reason: event.id, onMissing: skip }
                    - license.deactivate: { number: item.id, units: all }
                - licensee.setProperty: { number: event.acc, name: '"k"', value: 'mine ? "yes" : "no"' }
                - licensee.link: { number: event.acc, system: '"crm"', id: event.crm }
            """;

    private final MappingLoader loader = new MappingLoader();

    @Test
    void loadsEveryStepType() {
        final Mapping mapping = loader.load(FULL, "full.yaml");

        assertThat(mapping.source()).isEqualTo("demo");
        assertThat(mapping.verify()).isEqualTo(new Verify(VerifyType.HMAC_SHA256, "X-Sig", Encoding.BASE64));
        assertThat(mapping.input()).isEqualTo(InputFormat.JSON);
        assertThat(mapping.events().each()).isNotNull();
        assertThat(mapping.events().skip()).isNotNull();
        final List<Step> steps = mapping.on().get("buy");
        assertThat(steps).extracting(step -> step.getClass().getSimpleName()).containsExactly(
                "Claim", "EnsureLicensee", "ForEach", "SetLicenseeProperty", "LinkLicensee");
        assertThat(steps.getFirst().when()).isNotNull();
        assertThat(((Step.Claim) steps.getFirst()).as()).isEqualTo("mine");
        assertThat(((Step.SetLicenseeProperty) steps.get(3)).value().eval(Map.of("mine", true))).isEqualTo("yes");
        final Step.ForEach forEach = (Step.ForEach) steps.get(2);
        assertThat(forEach.requireMatch()).isTrue();
        assertThat(forEach.as()).isEqualTo("item");
        assertThat(forEach.steps()).hasSize(3);
        assertThat(((Step.DeactivateLicense) forEach.steps().get(1)).onMissing()).isEqualTo(OnMissing.SKIP);
        assertThat(((Step.DeactivateLicense) forEach.steps().get(2)).onMissing()).isEqualTo(OnMissing.FAIL);
        assertThat(((Step.DeactivateLicense) forEach.steps().get(2)).units().eval(Map.of())).isEqualTo("all");
    }

    @Test
    void ackIsAcceptedWithOneWarning(final CapturedOutput output) {
        loader.load(FULL, "full.yaml");
        assertThat(output.getAll().lines().filter(line -> line.contains("full.yaml:9: ack has no effect")))
                .hasSize(1);

        loader.load(HEAD + "on: {}\n", "d.yaml");
        assertThat(output.getAll()).doesNotContain("d.yaml");
    }

    @Test
    void defaultsToJsonWithOneEventPerRequest() {
        final Mapping mapping = loader.load(HEAD + "on: {}\n", "d.yaml");

        assertThat(mapping.input()).isEqualTo(InputFormat.JSON);
        assertThat(mapping.events().each()).isNull();
    }

    @Test
    void standardWebhooksNamesNoHeader() {
        final String yaml = """
                source: demo
                verify: { type: standard-webhooks }
                events: { id: event.id, type: event.type }
                on: {}
                """;

        assertThat(new MappingLoader().load(yaml, "demo.yaml").verify())
                .isEqualTo(new Verify(VerifyType.STANDARD_WEBHOOKS, null, null));
        for (final String field : List.of("header: X-Sig", "encoding: hex")) {
            assertThatThrownBy(() -> new MappingLoader()
                    .load(yaml.replace("standard-webhooks }", "standard-webhooks, " + field + " }"), "demo.yaml"))
                    .hasMessageContaining("demo.yaml:2: unknown key in verify");
        }
    }

    @Test
    void invalidExpressionNamesFileAndLine() {
        final String yaml = HEAD + "on:\n  buy:\n    - licensee.ensure: { number: 'event.(' }\n";

        assertThatThrownBy(() -> loader.load(yaml, "bad.yaml")).isInstanceOf(MappingException.class)
                .hasMessageContaining("bad.yaml:6");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            missing verify    | source: demo\\nevents: { id: event.id, type: event.type }\\non: {}                                          | verify
            unknown operation | HEADon: { buy: [ { license.destroy: { number: event.id } } ] }                                             | license.destroy
            unknown key       | HEADcolour: red\\non: {}                                                                                   | colour
            unknown argument  | HEADon: { buy: [ { licensee.ensure: { number: event.id, nick: event.id } } ] }                             | nick
            undeclared var    | HEADon: { buy: [ { licensee.ensure: { number: item.id } } ] }                                              | item
            units w/o reason  | HEADon: { buy: [ { license.deactivate: { number: event.id, units: event.q } } ] }                          | reason
            two operations    | HEADon: { buy: [ { licensee.ensure: { number: event.id }, license.deactivate: { number: event.id } } ] }   | one operation
            bad verify type   | source: demo\\nverify: { type: none, header: h }\\nevents: { id: event.id, type: event.type }\\non: {}      | none
            hmac w/o encoding | source: demo\\nverify: { type: hmac-sha256, header: h }\\nevents: { id: event.id, type: event.type }\\non: {} | encoding
            removed step      | HEADon: { buy: [ { licensee.read: { number: event.id, as: lic } } ] }                                      | r.yaml:4: licensee.read was removed in 3.1, use claim
            claim w/o as      | HEADon: { buy: [ { claim: { key: event.id, by: event.id } } ] }                                            | as
            bad ack           | HEADack: sometimes\\non: {}                                                                                 | sometimes
            bad source name   | source: ../x\\nverify: { type: token, header: h }\\nevents: { id: event.id, type: event.type }\\non: {}      | source
            """)
    void rejects(final String name, final String yaml, final String expected) {
        final String document = yaml.replace("HEAD", HEAD).replace("\\n", "\n");

        assertThatThrownBy(() -> loader.load(document, "r.yaml")).as(name).isInstanceOf(MappingException.class)
                .hasMessageContaining(expected);
    }

    @Test
    void expressionCannotSeeSecrets() {
        final Expression expression = ExpressionCompiler.compile("config.secret", Set.of("config"), "x:1");

        assertThatThrownBy(() -> expression.eval(Map.of("config", Map.of("productNumber", "P1"))))
                .isInstanceOf(ExpressionException.class).hasMessageContaining("x:1");
    }

    @Test
    void jsonIntegersCompareAsCelInts() {
        final Expression expression = ExpressionCompiler.compile("event.n > 1 && event.list[0] == 2",
                Set.of("event"), "x:1");

        assertThat(expression.eval(Map.of("event", Map.of("n", 2, "list", List.of(2))))).isEqualTo(true);
    }

    @Test
    void nullValuesCountAsAbsent() {
        final Expression expression = ExpressionCompiler.compile("has(event.a)", Set.of("event"), "x:1");
        final Map<String, Object> event = new java.util.HashMap<>();
        event.put("a", null);

        assertThat(expression.eval(Map.of("event", event))).isEqualTo(false);
    }
}
