package com.labs64.netlicensing.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The vectors are those of standardwebhooks.com. */
@ExtendWith(OutputCaptureExtension.class)
class StandardWebhooksTest {

    /** The public example of standardwebhooks.com, in two parts so that secret scanners do not report it. */
    private static final String SECRET = "whsec_"
            + "MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final String ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";
    private static final long SENT = 1614265330L;
    private static final byte[] BODY = "{\"test\": 2432232314}".getBytes(StandardCharsets.UTF_8);
    private static final String SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

    private static boolean verify(final String timestamp, final String signatures, final long secondsLater) {
        return StandardWebhooks.verify(SECRET, ID, timestamp, signatures, BODY,
                Instant.ofEpochSecond(SENT + secondsLater));
    }

    @Test
    void signsAndVerifiesTheTestVector() {
        assertThat(StandardWebhooks.sign(SECRET, ID, SENT, BODY)).isEqualTo(SIGNATURE);
        assertThat(verify(Long.toString(SENT), SIGNATURE, 0)).isTrue();
    }

    @Test
    void oneMatchingSignatureOfSeveralIsEnough() {
        final String other = StandardWebhooks.sign("another secret", ID, SENT, BODY);

        assertThat(verify(Long.toString(SENT), other + " " + SIGNATURE, 0)).isTrue();
        assertThat(verify(Long.toString(SENT), "v1,%%% v2,abc  " + SIGNATURE, 0)).isTrue();
        assertThat(verify(Long.toString(SENT), other + " " + other, 0)).isFalse();
    }

    @Test
    void aSecretWithoutThePrefixIsUsedAsText() {
        final String text = "plain secret";
        final String signature = StandardWebhooks.sign(text, ID, SENT, BODY);

        assertThat(StandardWebhooks.verify(text, ID, Long.toString(SENT), signature, BODY,
                Instant.ofEpochSecond(SENT))).isTrue();
        assertThat(StandardWebhooks.key(text)).isEqualTo(text.getBytes(StandardCharsets.UTF_8));
        assertThat(StandardWebhooks.key(SECRET)).isEqualTo(Base64.getDecoder().decode(SECRET.substring(6)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "whsec_", "whsec_%%%", "whsec_abc def" })
    void aPrefixedSecretMustBeBase64(final String secret) {
        assertThatThrownBy(() -> StandardWebhooks.key(secret)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aChangedBodyOrIdIsRejected() {
        final byte[] changed = "{\"test\": 2432232315}".getBytes(StandardCharsets.UTF_8);

        assertThat(StandardWebhooks.verify(SECRET, ID, Long.toString(SENT), SIGNATURE, changed,
                Instant.ofEpochSecond(SENT))).isFalse();
        assertThat(StandardWebhooks.verify(SECRET, "msg_other", Long.toString(SENT), SIGNATURE, BODY,
                Instant.ofEpochSecond(SENT))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = { -300, 300 })
    void aTimeFiveMinutesOffIsAccepted(final long off) {
        assertThat(verify(Long.toString(SENT), SIGNATURE, off)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = { -301, 301 })
    void aTimeFurtherOffIsRejectedAndTheLogSaysWhy(final long off, final CapturedOutput output) {
        assertThat(verify(Long.toString(SENT), SIGNATURE, off)).isFalse();
        assertThat(output.getAll()).contains("timestamp").doesNotContain(Long.toString(SENT), ID, SIGNATURE);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "yesterday", "1614265330.5", "99999999999999999999", "-9223372036854775808" })
    void anUnusableTimestampIsRejected(final String timestamp) {
        assertThat(verify(timestamp, SIGNATURE, 0)).isFalse();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", " ", "v1", "v1,", "v1,%%%", "v2,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=",
            "g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=" })
    void anUnusableSignatureIsRejected(final String signatures) {
        assertThat(verify(Long.toString(SENT), signatures, 0)).isFalse();
    }

    @Test
    void aMissingIdIsRejected() {
        assertThat(StandardWebhooks.verify(SECRET, null, Long.toString(SENT), SIGNATURE, BODY,
                Instant.ofEpochSecond(SENT))).isFalse();
    }
}
