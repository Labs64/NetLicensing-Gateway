package com.labs64.netlicensing.gateway.config;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.Mapping;

/** An enabled source: its mapping plus this deployment's settings. */
public record SourceRuntime(Mapping mapping, String secret, Account account, String productNumber,
        Map<String, String> products, Set<String> ignoredProducts, boolean acceptTestEvents) {

    /** What expressions may see as {@code config}. Never secrets. */
    public Map<String, Object> config() {
        return Map.of("products", products, "productIds", List.copyOf(products.keySet()),
                "acceptTestEvents", acceptTestEvents, "productNumber", productNumber);
    }

    @Override
    public String toString() {
        return "SourceRuntime[" + mapping.source() + "]";
    }
}
