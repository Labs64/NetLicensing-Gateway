package com.labs64.netlicensing.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.engine.Event;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;

class EventParserTest {

    private final EventParser parser = new EventParser();

    private static SourceRuntime source(final String input, final String events) {
        final String yaml = """
                source: demo
                verify: { type: token, header: X-T }
                input: %s
                events: %s
                on: {}
                """.formatted(input, events);
        return new SourceRuntime(new MappingLoader().load(yaml, "demo.yaml"), "s", new Account("u", "k"), "P1",
                Map.of(), Set.of(), false);
    }

    private static final SourceRuntime BATCH = source("json",
            "{ each: body.events, id: event.id, type: event.type, skip: \"!event.live\" }");

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void splitsABatch() {
        final List<Event> events = parser.parse(BATCH, bytes(
                "{\"events\":[{\"id\":\"a\",\"type\":\"x\",\"live\":true},{\"id\":7,\"type\":\"y\",\"live\":false}]}"));

        assertThat(events).extracting(Event::id).containsExactly("a", "7");
        assertThat(events).extracting(Event::type).containsExactly("x", "y");
        assertThat(events).extracting(Event::skip).containsExactly(false, true);
        assertThat(events.getFirst().raw()).containsEntry("live", true);
    }

    @Test
    void parsesAFormBody() {
        final SourceRuntime form = source("form", "{ id: event.a, type: event.n }");

        final List<Event> events = parser.parse(form, bytes("a=1&a=2&n=%C3%A9&empty"));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.id()).isEqualTo("1");
            assertThat(event.type()).isEqualTo("é");
            assertThat(event.raw()).containsEntry("empty", "");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "not json", "[1]", "{}", "{\"events\":{}}", "{\"events\":[1]}",
            "{\"events\":[{\"id\":\"\",\"type\":\"x\",\"live\":true}]}",
            "{\"events\":[{\"type\":\"x\",\"live\":true}]}", "{\"events\":[{\"id\":\"a\",\"type\":\"x\"}]}" })
    void rejectsUnusableBodies(final String body) {
        assertThatThrownBy(() -> parser.parse(BATCH, bytes(body))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBrokenFormEncoding() {
        assertThatThrownBy(() -> parser.parse(source("form", "{ id: event.a, type: event.a }"), bytes("a=%zz")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
