package com.labs64.netlicensing.gateway.engine;

import java.util.Map;

/** One event of a request. {@code raw} is what expressions see as {@code event}. */
public record Event(String id, String type, boolean skip, Map<String, Object> raw) {

    @Override
    public String toString() {
        return "Event[type=" + type + "]";
    }
}
