package com.plass.config;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityConfigSecretTest {

    /** Random ASCII letters and digits, so no valid secret literal is committed. */
    private static String randomText(int length) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < length; i++) {
            text.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return text.toString();
    }

    private static final String VALID = randomText(48);

    @Test
    void aMissingSecretIsRejectedWithAHowToFixHint() {
        assertThatThrownBy(() -> SecurityConfig.validatedSecret(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET")
                .hasMessageContaining("openssl rand");
    }

    @Test
    void aBlankSecretIsRejected() {
        for (String blank : new String[] {"", "   ", "\t\n"}) {
            assertThatThrownBy(() -> SecurityConfig.validatedSecret(blank))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("openssl rand");
        }
    }

    @Test
    void aSecretOf31BytesIsTooShort() {
        String thirtyOne = randomText(31);

        assertThatThrownBy(() -> SecurityConfig.validatedSecret(thirtyOne))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes")
                .hasMessageContaining("openssl rand");
    }

    @Test
    void aSecretOfExactly32BytesIsAccepted() {
        String thirtyTwo = randomText(32);

        assertThat(SecurityConfig.validatedSecret(thirtyTwo)).hasSize(32);
    }

    @Test
    void aCopiedExampleSecretIsRejectedWhateverTheCase() {
        for (String example : new String[] {
                "dev-only-secret-CHANGE-ME-0123456789abcdef",
                "dev-only-secret-Change-Me-0123456789abcdef",
                "dev-only-secret-change-me-0123456789abcdef"}) {
            assertThat(example.getBytes(StandardCharsets.UTF_8).length).isGreaterThanOrEqualTo(32);

            assertThatThrownBy(() -> SecurityConfig.validatedSecret(example))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("change-me")
                    .hasMessageContaining("openssl rand");
        }
    }

    @Test
    void lengthIsMeasuredInBytesNotCharacters() {
        String fifteenChars = "æ".repeat(15); // 30 bytes, too short
        String sixteenChars = "æ".repeat(16); // 32 bytes, long enough despite only 16 characters

        assertThatThrownBy(() -> SecurityConfig.validatedSecret(fifteenChars))
                .isInstanceOf(IllegalStateException.class);
        assertThat(SecurityConfig.validatedSecret(sixteenChars))
                .isEqualTo(sixteenChars.getBytes(StandardCharsets.UTF_8))
                .hasSize(32);
    }

    @Test
    void aValidSecretIsReturnedAsItsUtf8Bytes() {
        assertThat(SecurityConfig.validatedSecret(VALID)).isEqualTo(VALID.getBytes(StandardCharsets.UTF_8));
    }
}
