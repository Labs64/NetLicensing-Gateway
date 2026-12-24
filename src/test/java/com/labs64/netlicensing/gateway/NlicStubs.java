package com.labs64.netlicensing.gateway;

import java.util.Map;
import java.util.stream.Collectors;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;

/** NetLicensing XML responses for WireMock. */
public final class NlicStubs {

    private static final String OPEN = "<netlicensing xmlns=\"http://netlicensing.labs64.com/schema/context\">";

    private NlicStubs() {
    }

    public static ResponseDefinitionBuilder item(final String type, final Map<String, String> properties) {
        final String body = properties.entrySet().stream()
                .map(e -> "<property name=\"" + e.getKey() + "\">" + escape(e.getValue()) + "</property>")
                .collect(Collectors.joining());
        return WireMock.aResponse().withStatus(200).withHeader("Content-Type", "application/xml")
                .withBody(OPEN + "<infos/><items><item type=\"" + type + "\">" + body + "</item></items></netlicensing>");
    }

    public static ResponseDefinitionBuilder error(final int status, final String id, final String message) {
        return WireMock.aResponse().withStatus(status).withHeader("Content-Type", "application/xml")
                .withBody(OPEN + "<infos><info id=\"" + id + "\" type=\"ERROR\">" + escape(message)
                        + "</info></infos></netlicensing>");
    }

    private static String escape(final String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;");
    }
}
