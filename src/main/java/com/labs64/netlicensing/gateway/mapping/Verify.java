package com.labs64.netlicensing.gateway.mapping;

/**
 * How a request proves it comes from the source. {@code header} is null for Standard Webhooks, whose header names are
 * fixed; {@code encoding} is set for HMAC only.
 */
public record Verify(VerifyType type, String header, Encoding encoding) {
}
