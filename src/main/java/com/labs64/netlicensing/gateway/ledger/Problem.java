package com.labs64.netlicensing.gateway.ledger;

import static com.labs64.netlicensing.gateway.support.SafeLog.withoutAddress;

/**
 * Something an operator has to look at. Values that may be an e-mail address are masked, except in the key.
 *
 * @param key the same for every report of the same problem; never shown, as it may hold an e-mail address
 * @param reason a code or a short text without buyer data; other systems get to see it
 */
public record Problem(String key, String kind, String source, String reference, String reason) {

    public Problem {
        kind = withoutAddress(kind);
        source = withoutAddress(source);
        reference = withoutAddress(reference);
        reason = withoutAddress(reason);
    }
}
