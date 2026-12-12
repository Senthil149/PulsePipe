package com.pulsepipe.integration.webhook;

import com.pulsepipe.config.PulsePipeProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts and decrypts webhook signing secrets at rest using AES-256-GCM with a 12-byte random
 * IV and 128-bit authentication tag.
 *
 * <p>The master key is read exclusively from {@code PULSEPIPE_WEBHOOK_MASTER_KEY} (32-byte key,
 * Base64-encoded). Destinations in {@code SIMULATED} mode operate without requiring this key;
 * encryption or decryption fails clearly if no valid master key is configured.
 */
@Component
public class WebhookSecretCipher {
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final String PREFIX = "v1:";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String configuredKey;

    @Autowired
    public WebhookSecretCipher(PulsePipeProperties props) {
        String propKey = props != null && props.webhook() != null ? props.webhook().masterKey() : null;
        this.configuredKey = (propKey != null && !propKey.isBlank())
                ? propKey
                : System.getenv("PULSEPIPE_WEBHOOK_MASTER_KEY");
    }

    public WebhookSecretCipher(String base64MasterKey) {
        this.configuredKey = base64MasterKey;
    }

    public boolean isConfigured() {
        try {
            decodeKey(configuredKey);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    /**
     * Checks whether the given encrypted secret authenticates and decrypts under the configured master
     * key without returning or logging any secret material.
     */
    public boolean canDecrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return false;
        }
        try {
            String plain = decrypt(encoded);
            return plain != null && !plain.isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("Secret plaintext must not be empty");
        }
        SecretKey key = decodeKey(configuredKey);
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(encrypted);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt webhook secret", e);
        }
    }

    public String decrypt(String encoded) {
        if (encoded == null || !encoded.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Malformed encrypted webhook secret");
        }
        String[] parts = encoded.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Malformed encrypted webhook secret");
        }
        SecretKey key = decodeKey(configuredKey);
        final byte[] iv;
        final byte[] ciphertext;
        try {
            iv = Base64.getDecoder().decode(parts[0]);
            ciphertext = Base64.getDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Malformed Base64 payload in encrypted webhook secret", e);
        }
        if (iv.length != IV_BYTES || ciphertext.length == 0) {
            throw new IllegalArgumentException("Invalid IV or ciphertext length in encrypted webhook secret");
        }
        try {
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(ciphertext);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt or authenticate webhook secret", e);
        }
    }

    private static SecretKey decodeKey(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalStateException(
                    "PULSEPIPE_WEBHOOK_MASTER_KEY is not set; a Base64-encoded 32-byte key is required for webhook secrets");
        }
        final byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("PULSEPIPE_WEBHOOK_MASTER_KEY is not valid Base64", e);
        }
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException(
                    "PULSEPIPE_WEBHOOK_MASTER_KEY must decode to exactly 32 bytes (256 bits), got " + raw.length + " bytes");
        }
        return new SecretKeySpec(raw, "AES");
    }
}
