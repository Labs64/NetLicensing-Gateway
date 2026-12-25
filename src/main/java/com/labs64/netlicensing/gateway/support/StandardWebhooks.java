package com.labs64.netlicensing.gateway.support;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Signatures as described at standardwebhooks.com, for what comes in and what goes out. */
public final class StandardWebhooks {

    private static final Logger LOG = LoggerFactory.getLogger(StandardWebhooks.class);
    private static final String HMAC = "HmacSHA256";
    private static final String BASE64_SECRET = "whsec_";
    private static final String VERSION = "v1,";
    private static final long TOLERANCE_SECONDS = 300;

    private StandardWebhooks() {
    }

    /**
     * The bytes to sign with: base64 after {@code whsec_}, any other secret as its UTF-8 bytes.
     *
     * @throws IllegalArgumentException if nothing usable follows {@code whsec_}; the message holds no part of it
     */
    public static byte[] key(final String secret) {
        if (!secret.startsWith(BASE64_SECRET)) {
            return secret.getBytes(StandardCharsets.UTF_8);
        }
        final byte[] key = decode(secret.substring(BASE64_SECRET.length()));
        if (key == null || key.length == 0) {
            throw new IllegalArgumentException("the secret is not base64 after " + BASE64_SECRET);
        }
        return key;
    }

    /** @return the value of the {@code webhook-signature} header */
    public static String sign(final String secret, final String id, final long timestamp, final byte[] body) {
        return VERSION + Base64.getEncoder().encodeToString(mac(secret, id, Long.toString(timestamp), body));
    }

    /**
     * Each argument but the secret and the body may be anything a request holds, also null.
     *
     * @param signatures one or several, separated by spaces; one that matches is enough
     */
    public static boolean verify(final String secret, final String id, final String timestamp,
            final String signatures, final byte[] body, final Instant now) {
        if (id == null || timestamp == null || signatures == null) {
            return false;
        }
        final long sent;
        try {
            sent = Long.parseLong(timestamp);
        } catch (final NumberFormatException e) {
            return false;
        }
        if (sent < now.getEpochSecond() - TOLERANCE_SECONDS || sent > now.getEpochSecond() + TOLERANCE_SECONDS) {
            LOG.warn("webhook timestamp is more than {} seconds off: check the clocks of the sender and of this host",
                    TOLERANCE_SECONDS);
            return false;
        }
        final byte[] expected = mac(secret, id, timestamp, body);
        for (final String signature : signatures.split(" ")) {
            if (signature.startsWith(VERSION)
                    && MessageDigest.isEqual(expected, decode(signature.substring(VERSION.length())))) {
                return true;
            }
        }
        return false;
    }

    /** @return null if the text is not base64 */
    private static byte[] decode(final String text) {
        try {
            return Base64.getDecoder().decode(text);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] mac(final String secret, final String id, final String timestamp, final byte[] body) {
        try {
            final Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key(secret), HMAC));
            mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(HMAC + " is not available", e);
        }
    }
}
