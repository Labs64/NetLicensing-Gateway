package com.labs64.netlicensing.gateway.mapping;

/** How a request proves it comes from the source. {@code encoding} is null for tokens. */
public record Verify(VerifyType type, String header, Encoding encoding) {
}
