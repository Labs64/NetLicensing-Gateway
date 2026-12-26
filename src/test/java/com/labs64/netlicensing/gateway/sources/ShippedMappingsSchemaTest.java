package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.Yaml;

import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.out.TargetLoader;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.json.JsonMapper;

class ShippedMappingsSchemaTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final Schema sources = schema("schema/mapping.schema.json");
    private final Schema targets = schema("schema/target.schema.json");

    private Schema schema(final String file) {
        return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(json.readTree(SourceTestSupport.read(file)));
    }

    private int errors(final String yaml) {
        return errors(sources, yaml);
    }

    private int errors(final Schema schema, final String yaml) {
        final Map<Object, Object> document = new LinkedHashMap<>(new Yaml().load(yaml));
        // this YAML 1.1 parser reads the key "on" as true; the gateway and YAML 1.2 editors read it as text
        final Object on = document.remove(Boolean.TRUE);
        if (on != null) {
            document.put("on", on);
        }
        return schema.validate(json.valueToTree(document)).size();
    }

    @Test
    void everyShippedMappingIsValid() throws Exception {
        int files = 0;
        try (DirectoryStream<Path> mappings = Files.newDirectoryStream(Path.of("src/main/resources/sources"))) {
            for (final Path mapping : mappings) {
                assertThat(errors(Files.readString(mapping))).as(mapping.toString()).isZero();
                files++;
            }
        }
        assertThat(files).isEqualTo(7);
    }

    @Test
    void standardWebhooksNamesNoHeaderAndNoEncoding() {
        final String shop = SourceTestSupport.read("src/main/resources/sources/shop.yaml");

        assertThat(errors(shop.replace("standard-webhooks }", "standard-webhooks, header: X }"))).isPositive();
        assertThat(errors(shop.replace("standard-webhooks }", "standard-webhooks, encoding: hex }"))).isPositive();
        assertThat(errors(shop.replace("standard-webhooks }", "token, header: X }"))).isZero();
    }

    @Test
    void unknownKeysAreInvalid() {
        assertThat(errors(SourceTestSupport.read("src/main/resources/sources/example.yaml") + "colour: red\n"))
                .isPositive();
    }

    @Test
    void theShippedTargetIsValid() {
        assertThat(errors(targets, SourceTestSupport.read("src/main/resources/targets/webhook.yaml"))).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            auth: standard-webhooks                             | true
            auth: { type: header, header: X-Key }               | true
            on: { license.created: { when: 'true', send: {} } } | true
            auth: token                                         | false
            auth: { type: header }                              | false
            url: https://crm.test                               | false
            target: My_CRM                                      | false
            on: { license.renewed: {} }                         | false
            on: { license.created: { sent: {} } }               | false
            """)
    void theSchemaOfTargetsKnowsWhatTheLoaderDoes(final String line, final boolean valid) {
        final String yaml = Stream.of("target: a", "on: {}").filter(other -> !line.startsWith(other.split(":")[0]))
                .collect(Collectors.joining("\n", "", "\n")) + line + "\n";

        assertThat(errors(targets, yaml) == 0).isEqualTo(valid);
        if (valid) {
            new TargetLoader().load(yaml, "t.yaml");
        } else {
            assertThatThrownBy(() -> new TargetLoader().load(yaml, "t.yaml")).isInstanceOf(MappingException.class);
        }
    }
}
