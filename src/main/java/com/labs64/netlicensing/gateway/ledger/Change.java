package com.labs64.netlicensing.gateway.ledger;

import static com.labs64.netlicensing.gateway.support.SafeLog.withoutAddress;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Something other systems may want to know. Never holds an e-mail address, event content or a secret: a value that may
 * be an address is masked, and such a customer id is left out, because a masked id would be a wrong one.
 */
public record Change(String id, String type, int version, Instant at, String source, String customer,
        Map<String, String> customerIds, String license, String product, String template, String reason,
        String reference) {

    public Change {
        source = withoutAddress(source);
        customer = withoutAddress(customer);
        if (customerIds != null) {
            customerIds = new TreeMap<>(customerIds);
            customerIds.entrySet().removeIf(entry -> entry.getKey().contains("@") || entry.getValue().contains("@"));
        }
        license = withoutAddress(license);
        product = withoutAddress(product);
        template = withoutAddress(template);
        reason = withoutAddress(reason);
        reference = withoutAddress(reference);
    }

    /** The opposite of {@link #toMap}. */
    @SuppressWarnings("unchecked")
    public static Change of(final Map<String, Object> fields) {
        return new Change((String) fields.get("id"), (String) fields.get("type"), (Integer) fields.get("version"),
                Instant.parse((String) fields.get("at")), (String) fields.get("source"),
                (String) fields.get("customer"), (Map<String, String>) fields.get("customerIds"),
                (String) fields.get("license"), (String) fields.get("product"), (String) fields.get("template"),
                (String) fields.get("reason"), (String) fields.get("reference"));
    }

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
