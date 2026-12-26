package com.labs64.netlicensing.gateway.support;

/** Makes a value from a request fit for a log line, or for other systems. */
public final class SafeLog {

    private SafeLog() {
    }

    public static String mask(final String value) {
        if (value == null) {
            return "null";
        }
        return value.indexOf('@') >= 0 ? "***" : value.replace('\r', '_').replace('\n', '_');
    }

    /** Makes a value from a request fit for a terminal, which some characters would control. */
    public static String printable(final String value) {
        return mask(value).replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "");
    }

    /** Hides a value that may be an e-mail address and leaves any other as it is, null included. */
    public static String withoutAddress(final String value) {
        return value != null && value.indexOf('@') >= 0 ? mask(value) : value;
    }
}
