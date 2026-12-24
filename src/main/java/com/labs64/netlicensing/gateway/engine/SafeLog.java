package com.labs64.netlicensing.gateway.engine;

/** Makes a value from a request fit for a log line. */
public final class SafeLog {

    private SafeLog() {
    }

    public static String mask(final String value) {
        if (value == null) {
            return "null";
        }
        return value.indexOf('@') >= 0 ? "***" : value.replace('\r', '_').replace('\n', '_');
    }
}
