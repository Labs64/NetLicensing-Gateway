package com.labs64.netlicensing.gateway.ledger;

import java.util.Map;

/** @param suffixed whether licenses are called number-1, number-2, ...; otherwise there is one, called number */
public record GrantRequest(String source, String number, String customer, String product, String template,
        Map<String, String> properties, int bought, boolean suffixed) {
}
