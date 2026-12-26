package com.labs64.netlicensing.gateway.mapping;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;

/** A compiled CEL expression. */
public final class Expression {

    private final String location;
    private final CelRuntime.Program program;

    Expression(final String location, final CelRuntime.Program program) {
        this.location = location;
        this.program = program;
    }

    public Object eval(final Map<String, Object> variables) {
        try {
            final Map<String, Object> converted = new LinkedHashMap<>();
            variables.forEach((name, value) -> converted.put(name, toCel(value)));
            return program.eval(converted);
        } catch (final CelEvaluationException | RuntimeException e) {
            throw new ExpressionException(location);
        }
    }

    public String location() {
        return location;
    }

    /** JSON integers are Java Integers but CEL ints are Longs; JSON null counts as absent. */
    private static Object toCel(final Object value) {
        return switch (value) {
            case Integer number -> number.longValue();
            case Map<?, ?> map -> {
                final Map<Object, Object> result = new LinkedHashMap<>();
                map.forEach((key, entry) -> {
                    if (entry != null) {
                        result.put(key, toCel(entry));
                    }
                });
                yield result;
            }
            case List<?> list -> list.stream().filter(Objects::nonNull).map(Expression::toCel).toList();
            default -> value;
        };
    }
}
