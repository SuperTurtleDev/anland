package com.anland.consumer;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Only an opted-in access password is persisted. The key stays in Android Keystore. */
final class SharePassword {
    private static final String KEY = "anland.desktop.share.password.v1";
    private static final String STORE = "AndroidKeyStore";
    private static final String AES = "AES/GCM/NoPadding";
    private final SharedPreferences password, devices;

    SharePassword(Context context) {
        password = context.getSharedPreferences("share_password", Context.MODE_PRIVATE);
        devices = context.getSharedPreferences("share_devices", Context.MODE_PRIVATE);
    }

    private static SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        SecretKey saved = (SecretKey) store.getKey(KEY, null);
        if (saved != null || !create) return saved;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    String load() {
        String data = password.getString("data", null);
        if (data == null) return null;
        try {
            Cipher cipher = Cipher.getInstance(AES);
            byte[] iv = Base64.getDecoder().decode(password.getString("iv", ""));
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(Base64.getDecoder().decode(data)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException | RuntimeException unavailable) {
            forget();
            return null;
        }
    }

    void forget() {
        devices.edit().clear().apply();
        password.edit().clear().apply();
    }

    SharedPreferences configure(String secret, boolean remember) {
        if (!remember) {
            forget();
            return null;
        }
        if (secret.equals(load())) return devices;
        forget();
        try {
            Cipher cipher = Cipher.getInstance(AES);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] data = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            if (password.edit().putString("data", Base64.getEncoder().encodeToString(data))
                    .putString("iv", Base64.getEncoder().encodeToString(cipher.getIV())).commit())
                return devices;
        } catch (GeneralSecurityException | IOException | RuntimeException unavailable) {
            // Sharing still works without saving a password.
        }
        forget();
        return null;
    }
}
