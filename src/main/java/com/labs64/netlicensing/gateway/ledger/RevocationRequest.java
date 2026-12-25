package com.labs64.netlicensing.gateway.ledger;

/**
 * @param product may be null
 * @param reason identifies the revocation within its grant, may be null
 * @param units null means all
 * @param matchGroup unique within the source; null unless the step is inside a requireMatch loop
 * @param eventId names the event when none of its group finds its purchase; may be null
 */
public record RevocationRequest(String source, String grantNumber, String product, String reason, Integer units,
        Report report, String matchGroup, String eventId) {

    /** Whether to report that there is nothing to revoke: always, if the whole group finds nothing, or never. */
    public enum Report { ALWAYS, GROUP, NEVER }
}
