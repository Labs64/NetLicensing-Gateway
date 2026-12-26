package com.labs64.netlicensing.gateway.out;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.mapping.Expression;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;

import dev.cel.common.values.NullValue;

/**
 * Which changes a target hears about, and what the messages look like.
 *
 * @param authHeader the header that carries the secret; null if messages are signed instead
 * @param on type of change to rule
 */
public record TargetFile(String name, String authHeader, Map<String, Rule> on) {

    /**
     * @param when null if there is no condition
     * @param send null for the whole change
     */
    public record Rule(Expression when, Map<String, Expression> send) {
    }

    /** @throws ExpressionException if the condition cannot be evaluated or is neither true nor false */
    public boolean wants(final Change change) {
        final Rule rule = on.get(change.type());
        if (rule == null || rule.when() == null) {
            return rule != null;
        }
        if (rule.when().eval(variables(change)) instanceof Boolean wanted) {
            return wanted;
        }
        throw new ExpressionException(rule.when().location());
    }

    /**
     * Ready to be written as JSON, and the same for every call. Only for a change that is wanted.
     *
     * @throws ExpressionException if a value is missing or does not fit into JSON
     */
    public Map<String, Object> message(final Change change) {
        final Map<String, Expression> send = on.get(change.type()).send();
        if (send == null) {
            return change.toMap();
        }
        final Map<String, Object> message = new LinkedHashMap<>();
        send.forEach((field, expression) -> {
            final Object value = json(expression.eval(variables(change)), expression);
            if (value != null) {
                message.put(field, value);
            }
        });
        return message;
    }

    private static Map<String, Object> variables(final Change change) {
        return Map.of(TargetLoader.CHANGE, change.toMap());
    }

    private static Object json(final Object value, final Expression expression) {
        return switch (value) {
            case null -> null;
            case NullValue none -> null;
            case String text -> text;
            case Boolean flag -> flag;
            case Long number -> number;
            case Double number when Double.isFinite(number) -> number;
            case List<?> list -> {
                final List<Object> items = new ArrayList<>();
                list.forEach(item -> items.add(json(item, expression)));
                yield items;
            }
            case Map<?, ?> map -> {
                final Map<String, Object> fields = new LinkedHashMap<>();
                map.forEach((key, item) -> {
                    if (!(key instanceof String name)) {
                        throw new ExpressionException(expression.location());
                    }
                    fields.put(name, json(item, expression));
                });
                yield fields;
            }
            default -> throw new ExpressionException(expression.location());
        };
    }
}
