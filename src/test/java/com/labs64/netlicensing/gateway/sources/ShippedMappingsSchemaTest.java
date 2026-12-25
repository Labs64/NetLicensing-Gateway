package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.json.JsonMapper;

class ShippedMappingsSchemaTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(json.readTree(SourceTestSupport.read("schema/mapping.schema.json")));

    private int errors(final String yaml) {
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
        assertThat(files).isEqualTo(4);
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
}
