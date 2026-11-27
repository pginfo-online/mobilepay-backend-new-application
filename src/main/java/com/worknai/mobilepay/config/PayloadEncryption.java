package com.worknai.mobilepay.config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class PayloadEncryption {
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    PayloadEncryption(ApplicationConfig.DataKey key) {
        this.key = key.bytes();
    }

    public byte[] encrypt(String context, byte[] data) {
        byte[] iv = new byte[12];
        random.nextBytes(iv);
        byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, context, data, iv);
        return ByteBuffer.allocate(1 + iv.length + encrypted.length).put((byte) 1).put(iv).put(encrypted).array();
    }

    public byte[] decrypt(String context, byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        if (buffer.remaining() < 29 || buffer.get() != 1) {
            throw new IllegalArgumentException("Invalid encrypted payload");
        }
        byte[] iv = new byte[12];
        buffer.get(iv);
        byte[] data = new byte[buffer.remaining()];
        buffer.get(data);
        return cipher(Cipher.DECRYPT_MODE, context, data, iv);
    }

    private byte[] cipher(int mode, String context, byte[] bytes, byte[] iv) {
        if (key.length == 0) {
            throw com.worknai.mobilepay.common.ApiException.unavailable("DATA_KEY_UNAVAILABLE");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(bytes);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Payload encryption failed", exception);
        }
    }
}
