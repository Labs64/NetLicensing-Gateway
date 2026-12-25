package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.labs64.netlicensing.gateway.mapping.Encoding;
import com.labs64.netlicensing.gateway.mapping.Verify;
import com.labs64.netlicensing.gateway.mapping.VerifyType;

class RequestVerifierTest {

    private static final byte[] BODY = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
    private final RequestVerifier verifier = new RequestVerifier();

    private static byte[] mac(final byte[] body) throws Exception {
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("s3cret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(body);
    }

    @Test
    void acceptsCorrectHmacInBothEncodings() throws Exception {
        final Verify base64 = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.BASE64);
        final Verify hex = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.HEX);

        assertThat(verifier.verify(base64, "s3cret", BODY, Base64.getEncoder().encodeToString(mac(BODY)))).isTrue();
        assertThat(verifier.verify(hex, "s3cret", BODY, HexFormat.of().formatHex(mac(BODY)))).isTrue();
    }

    @Test
    void rejectsChangedBodyAndBadHeaders() throws Exception {
        final Verify rule = new Verify(VerifyType.HMAC_SHA256, "X", Encoding.BASE64);
        final String signature = Base64.getEncoder().encodeToString(mac(BODY));

        assertThat(verifier.verify(rule, "s3cret", "{\"a\":2}".getBytes(StandardCharsets.UTF_8), signature)).isFalse();
        assertThat(verifier.verify(rule, "other", BODY, signature)).isFalse();
        assertThat(verifier.verify(rule, "s3cret", BODY, null)).isFalse();
        assertThat(verifier.verify(rule, "s3cret", BODY, "")).isFalse();
        assertThat(verifier.verify(rule, "s3cret", BODY, "%%%")).isFalse();
        assertThat(verifier.verify(new Verify(VerifyType.HMAC_SHA256, "X", Encoding.HEX), "s3cret", BODY, "zz"))
                .isFalse();
    }

    @Test
    void tokenMustMatchExactly() {
        final Verify rule = new Verify(VerifyType.TOKEN, "X", null);

        assertThat(verifier.verify(rule, "tok", BODY, "tok")).isTrue();
        assertThat(verifier.verify(rule, "tok", BODY, "tok ")).isFalse();
        assertThat(verifier.verify(rule, "tok", BODY, "to")).isFalse();
        assertThat(verifier.verify(rule, "tok", BODY, null)).isFalse();
    }
}
