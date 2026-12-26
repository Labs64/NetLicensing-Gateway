package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.mapping.MappingException;

@ExtendWith(OutputCaptureExtension.class)
class EventSourcesTest {

    private record JavaSource(String name) implements EventSource {

        @Override
        public boolean verify(final byte[] body, final UnaryOperator<String> header) {
            return true;
        }

        @Override
        public List<Event> parse(final byte[] body) {
            return List.of();
        }

        @Override
        public boolean handles(final String type) {
            return true;
        }

        @Override
        public void apply(final Event event, final LedgerWriter ledger) {
            // records nothing
        }
    }

    private static GatewayProperties.Source settings(final String secret) {
        return new GatewayProperties.Source(secret, "P1", "a=E1", List.of(), false, null, null);
    }

    private static EventSources sources(final Map<String, GatewayProperties.Source> settings,
            final EventSource... beans) {
        final SourceRegistry registry = new SourceRegistry(new GatewayProperties(
                new GatewayProperties.Netlicensing("http://nlic", "key"), null, settings, null));
        return new EventSources(registry, List.of(beans), new RequestVerifier(), new EventParser(),
                new MappingRunner());
    }

    @Test
    void findsMappingFilesAndJavaSources(final CapturedOutput output) {
        final EventSource java = new JavaSource("java");
        final EventSources sources = sources(Map.of("example", settings("s"), "fastspring", settings("")), java);

        assertThat(sources.find("example")).get().isInstanceOf(YamlEventSource.class)
                .extracting(EventSource::name).isEqualTo("example");
        assertThat(sources.find("java")).containsSame(java);
        assertThat(sources.find("fastspring")).as("no secret").isEmpty();
        assertThat(sources.find("nope")).isEmpty();
        assertThat(output.getAll()).contains("Enabled sources: [example, java]");
    }

    @Test
    void aMappingFileChecksTheHeaderItNames() {
        final EventSource example = sources(Map.of("example", settings("s"))).find("example").orElseThrow();

        assertThat(example.verify(new byte[0], Map.of("X-Gateway-Token", "s")::get)).isTrue();
        assertThat(example.verify(new byte[0], Map.of("X-Gateway-Token", "t")::get)).isFalse();
        assertThat(example.verify(new byte[0], Map.of("X-Other", "s")::get)).isFalse();
    }

    @Test
    void twoSourcesWithOneNameStopTheStart() {
        assertThatThrownBy(() -> sources(Map.of("example", settings("s")), new JavaSource("example")))
                .isInstanceOf(MappingException.class).hasMessageContaining("'example' is defined twice");
        assertThatThrownBy(() -> sources(Map.of(), new JavaSource("java"), new JavaSource("java")))
                .hasMessageContaining("'java' is defined twice");
    }

    @Test
    void aSecretNeedsAMappingFileOrAJavaSource() {
        assertThatThrownBy(() -> sources(Map.of("java", settings("s"))))
                .isInstanceOf(MappingException.class).hasMessageContaining("'java' has a secret but no mapping file");

        assertThat(sources(Map.of("java", settings("s")), new JavaSource("java")).find("java")).isPresent();
    }

    @Test
    void warnsWithoutAnySource(final CapturedOutput output) {
        sources(Map.of());

        assertThat(output.getAll()).contains("No source is enabled");
    }
}
