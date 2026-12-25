package com.labs64.netlicensing.gateway.ledger;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Something other systems may want to know. Never holds an e-mail address, event content or a secret. */
public record Change(String id, String type, int version, Instant at, String source, String customer,
        Map<String, String> customerIds, String license, String product, String template, String reason,
        String reference) {

    /** The fields that apply, as other systems see them. */
    public Map<String, Object> toMap() {
        final Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("id", id);
        fields.put("type", type);
        fields.put("version", version);
        fields.put("at", at.toString());
        fields.put("source", source);
        fields.put("customer", customer);
        fields.put("customerIds", customerIds);
        fields.put("license", license);
        fields.put("product", product);
        fields.put("template", template);
        fields.put("reason", reason);
        fields.put("reference", reference);
        fields.values().removeIf(value -> value == null);
        return fields;
    }
}
