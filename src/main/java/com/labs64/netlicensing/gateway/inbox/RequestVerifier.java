package com.labs64.netlicensing.gateway.inbox;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.function.UnaryOperator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.mapping.Encoding;
import com.labs64.netlicensing.gateway.mapping.Verify;
import com.labs64.netlicensing.gateway.mapping.VerifyType;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

/** Checks that a request comes from the source, in constant time. */
@Component
public class RequestVerifier {

    private static final String HMAC = "HmacSHA256";

    private final Clock clock;

    public RequestVerifier() {
        this(Clock.systemUTC());
    }

    RequestVerifier(final Clock clock) {
        this.clock = clock;
    }

    /** @param header gives the value of a request header, null if there is none */
    public boolean verify(final Verify rule, final String secret, final byte[] body,
            final UnaryOperator<String> header) {
        if (rule.type() == VerifyType.STANDARD_WEBHOOKS) {
            return StandardWebhooks.verify(secret, header.apply("webhook-id"), header.apply("webhook-timestamp"),
                    header.apply("webhook-signature"), body, clock.instant());
        }
        final String headerValue = header.apply(rule.header());
        if (headerValue == null || headerValue.isEmpty()) {
            return false;
        }
        final byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if (rule.type() == VerifyType.TOKEN) {
            return MessageDigest.isEqual(key, headerValue.getBytes(StandardCharsets.UTF_8));
        }
        try {
            final byte[] given = rule.encoding() == Encoding.BASE64
                    ? Base64.getDecoder().decode(headerValue)
                    : HexFormat.of().parseHex(headerValue);
            final Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return MessageDigest.isEqual(mac.doFinal(body), given);
        } catch (final IllegalArgumentException e) {
            return false;
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(HMAC + " is not available", e);
        }
    }
}
