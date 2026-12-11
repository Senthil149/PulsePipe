package com.pulsepipe.unit;

import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSecretCipherTest {
    private static final String KEY_1 = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final String KEY_2 = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));

    @Test
    void encryptsAndDecryptsRoundTripWithUniqueIvs() {
        WebhookSecretCipher cipher = new WebhookSecretCipher(KEY_1);
        assertThat(cipher.isConfigured()).isTrue();

        String secret = "whsec_ab12cd34_super-secret-value-with-utf8-✓";
        String enc1 = cipher.encrypt(secret);
        String enc2 = cipher.encrypt(secret);

        assertThat(enc1).startsWith("v1:").isNotEqualTo(enc2);
        assertThat(enc1).doesNotContain(secret);
        assertThat(cipher.decrypt(enc1)).isEqualTo(secret);
        assertThat(cipher.decrypt(enc2)).isEqualTo(secret);
    }

    @Test
    void detectsTamperedCiphertextOrWrongKey() {
        WebhookSecretCipher cipher = new WebhookSecretCipher(KEY_1);
        String enc = cipher.encrypt("whsec_test_12345");
        String[] parts = enc.split(":");
        byte[] bytes = Base64.getDecoder().decode(parts[2]);
        bytes[0] ^= 0x01;
        String tampered = parts[0] + ":" + parts[1] + ":" + Base64.getEncoder().encodeToString(bytes);

        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new WebhookSecretCipher(KEY_2).decrypt(enc)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decrypt("v0:abc:def")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.decrypt("v1:not-valid-base64:abc")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failsClearlyWhenMasterKeyIsMissingOrInvalid() {
        WebhookSecretCipher missing = new WebhookSecretCipher((String) null);
        assertThat(missing.isConfigured()).isFalse();
        assertThatThrownBy(() -> missing.encrypt("whsec_123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PULSEPIPE_WEBHOOK_MASTER_KEY");

        WebhookSecretCipher blank = new WebhookSecretCipher("   ");
        assertThat(blank.isConfigured()).isFalse();
        assertThatThrownBy(() -> blank.decrypt("v1:AAAAAAAAAAAAAAAA:AAAA"))
                .isInstanceOf(IllegalStateException.class);

        WebhookSecretCipher notBase64 = new WebhookSecretCipher("not-base64!!!");
        assertThat(notBase64.isConfigured()).isFalse();
        assertThatThrownBy(() -> notBase64.encrypt("whsec_123")).isInstanceOf(IllegalStateException.class);

        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        WebhookSecretCipher wrongLen = new WebhookSecretCipher(shortKey);
        assertThat(wrongLen.isConfigured()).isFalse();
        assertThatThrownBy(() -> wrongLen.encrypt("whsec_123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }
}
