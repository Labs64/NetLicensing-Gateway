package com.labs64.netlicensing.gateway.inbox;

import java.util.Map;

/**
 * One event of a request.
 *
 * @param id different for every event of a source; one that comes again is taken for a repetition
 * @param raw what expressions see as {@code event}
 */
public record Event(String id, String type, boolean skip, Map<String, Object> raw) {

    @Override
    public String toString() {
        return "Event[type=" + type + "]";
    }
}
