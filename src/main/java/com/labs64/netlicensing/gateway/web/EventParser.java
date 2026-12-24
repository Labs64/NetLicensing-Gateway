package com.labs64.netlicensing.gateway.web;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.engine.Event;
import com.labs64.netlicensing.gateway.mapping.Events;
import com.labs64.netlicensing.gateway.mapping.Expression;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;
import com.labs64.netlicensing.gateway.mapping.InputFormat;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Turns a verified request body into events. Failures carry no body content. */
@Component
public class EventParser {

    private final JsonMapper json = JsonMapper.builder().build();

    public List<Event> parse(final SourceRuntime source, final byte[] body) {
        final Map<String, Object> document = source.mapping().input() == InputFormat.JSON ? json(body) : form(body);
        final Events rules = source.mapping().events();
        final Map<String, Object> config = source.config();
        try {
            final Object items = rules.each() == null
                    ? List.of(document)
                    : rules.each().eval(Map.of("body", document, "config", config));
            if (!(items instanceof List<?> list)) {
                throw new IllegalArgumentException("events are not a list");
            }
            final List<Event> events = new ArrayList<>();
            for (final Object item : list) {
                events.add(event(rules, config, object(item)));
            }
            return events;
        } catch (final ExpressionException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static Event event(final Events rules, final Map<String, Object> config, final Map<String, Object> raw) {
        final Map<String, Object> variables = Map.of("event", raw, "config", config);
        final boolean skip = rules.skip() != null && Boolean.TRUE.equals(rules.skip().eval(variables));
        return new Event(text(rules.id(), variables), text(rules.type(), variables), skip, raw);
    }

    private static String text(final Expression expression, final Map<String, Object> variables) {
        final Object value = expression.eval(variables);
        if ((value instanceof String || value instanceof Long) && !value.toString().isBlank()) {
            return value.toString();
        }
        throw new IllegalArgumentException("event without id or type at " + expression.location());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IllegalArgumentException("event is not an object");
    }

    private Map<String, Object> json(final byte[] body) {
        try {
            return object(json.readValue(body, Object.class));
        } catch (final JacksonException e) {
            throw new IllegalArgumentException("body is not JSON");
        }
    }

    private static Map<String, Object> form(final byte[] body) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        for (final String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            if (!pair.isEmpty()) {
                final int split = pair.indexOf('=');
                final String name = split < 0 ? pair : pair.substring(0, split);
                final String value = split < 0 ? "" : pair.substring(split + 1);
                fields.putIfAbsent(URLDecoder.decode(name, StandardCharsets.UTF_8),
                        URLDecoder.decode(value, StandardCharsets.UTF_8));
            }
        }
        return fields;
    }
}
