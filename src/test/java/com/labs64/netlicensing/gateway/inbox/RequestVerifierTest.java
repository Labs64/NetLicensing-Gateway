package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.labs64.netlicensing.gateway.mapping.Encoding;
import com.labs64.netlicensing.gateway.mapping.Verify;
import com.labs64.netlicensing.gateway.mapping.VerifyType;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

class RequestVerifierTest {

    private static final byte[] BODY = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
    private final RequestVerifier verifier = new RequestVerifier();

    private static byte[] mac(final byte[] body) throws Exception {
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("s3cret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(body);
    }

    private boolean verify(final Verify rule, final String secret, final byte[] body, final String value) {
        return verifier.verify(rule, secret, body, name -> "X".equals(name) ? value : null);
    }

    @Test
    void standardWebhooksReadsItsThreeHeadersAndChecksTheTimeAgainstTheClock() {
        final Instant sent = Instant.parse("2026-12-25T10:00:00Z");
        final Verify rule = new Verify(VerifyType.STANDARD_WEBHOOKS, null, null);
        final Map<String, String> headers = Map.of("webhook-id", "msg_1",
                "webhook-timestamp", Long.toString(sent.getEpochSecond()),
                "webhook-signature", StandardWebhooks.sign("s3cret", "msg_1", sent.getEpochSecond(), BODY));
        final RequestVerifier now = new RequestVerifier(Clock.fixed(sent.plusSeconds(300), ZoneOffset.UTC));
        final RequestVerifier later = new RequestVerifier(Clock.fixed(sent.plusSeconds(301), ZoneOffset.UTC));

        assertThat(now.verify(rule, "s3cret", BODY, headers::get)).isTrue();
        assertThat(now.verify(rule, "other", BODY, headers::get)).isFalse();
        assertThat(now.verify(rule, "s3cret", BODY, name -> null)).isFalse();
        assertThat(later.verify(rule, "s3cret", BODY, headers::get)).isFalse();
    }

    @Test
    void acceptsCorrectHmacInBothEncodings() throws Exception {
        final Verify base64 = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.BASE64);
        final Verify hex = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.HEX);

        assertThat(verify(base64, "s3cret", BODY, Base64.getEncoder().encodeToString(mac(BODY)))).isTrue();
        assertThat(verify(hex, "s3cret", BODY, HexFormat.of().formatHex(mac(BODY)))).isTrue();
    }

    @Test
    void rejectsChangedBodyAndBadHeaders() throws Exception {
        final Verify rule = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.BASE64);
        final String signature = Base64.getEncoder().encodeToString(mac(BODY));

        assertThat(verify(rule, "s3cret", "{\"a\":2}".getBytes(StandardCharsets.UTF_8), signature)).isFalse();
        assertThat(verify(rule, "other", BODY, signature)).isFalse();
        assertThat(verify(rule, "s3cret", BODY, null)).isFalse();
        assertThat(verify(rule, "s3cret", BODY, "")).isFalse();
        assertThat(verify(rule, "s3cret", BODY, "%%%")).isFalse();
        assertThat(verify(new Verify(VerifyType.HMAC_SHA256, "X", Encoding.HEX), "s3cret", BODY, "zz"))
                .isFalse();
    }

    @Test
    void tokenMustMatchExactly() {
        final Verify rule = new Verify(VerifyType.TOKEN, "X", null);

        assertThat(verify(rule, "tok", BODY, "tok")).isTrue();
        assertThat(verify(rule, "tok", BODY, "tok ")).isFalse();
        assertThat(verify(rule, "tok", BODY, "to")).isFalse();
        assertThat(verify(rule, "tok", BODY, null)).isFalse();
    }
}
