package com.labs64.netlicensing.gateway.out;

import java.time.Instant;

import com.labs64.netlicensing.gateway.support.Counts;

/**
 * How the deliveries to one target are going, for operators.
 *
 * @param enabled whether it is switched on
 * @param lastSuccess null if there is none among the deliveries that are still kept
 */
public record TargetReport(String name, boolean enabled, Counts deliveries, Instant lastSuccess) {
}
