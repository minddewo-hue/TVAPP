package com.familytv.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Manages stable device IDs and origin-scoped 256-bit cryptographically random device keys,
 * encrypting stored keys at rest via Android KeyStore ({@code AES/GCM/NoPadding}) while
 * seamlessly migrating existing paired TVs so upgrades do not require re-pairing.
 */
final class DeviceIdentityStore {
    private static final String TAG = "DeviceIdentityStore";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String MASTER_KEY_ALIAS = "familytv_device_key_master_v1";
    private static final String PREF_DEVICE_ID = "device_id";
    private static final String PREF_SERVER_ADDRESS = "server_address";
    private static final String PREF_ENC_KEY_PREFIX = "encPairKey.";
    private static final String PREF_LEGACY_KEY_PREFIX = "pairKey.";
    private static final String PREF_LEGACY_HW_MIGRATED = "legacy_hw_pairkey_migrated";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;

    private final Context context;
    private final SharedPreferences prefs;
    private final SecureRandom random = new SecureRandom();

    DeviceIdentityStore(Context context, SharedPreferences prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
    }

    synchronized String deviceId() {
        String hwId = stableHardwareId();
        if (!hwId.isEmpty()) {
            String derived = hexPrefix(
                sha256Bytes("familytv:device:v1:" + context.getPackageName() + ":" + hwId), 16);
            if (!derived.isEmpty()) {
                if (!derived.equals(prefs.getString(PREF_DEVICE_ID, ""))) {
                    prefs.edit().putString(PREF_DEVICE_ID, derived).apply();
                }
                return derived;
            }
        }
        String existing = prefs.getString(PREF_DEVICE_ID, "");
        if (existing != null && existing.matches("[A-Za-z0-9_-]{8,64}")) {
            return existing;
        }
        String generated = UUID.randomUUID().toString().replace("-", "");
        prefs.edit().putString(PREF_DEVICE_ID, generated).apply();
        return generated;
    }

    synchronized String deviceKey(String serverAddress) {
        String normalized = ServerApi.normalize(serverAddress);
        String encPrefName = PREF_ENC_KEY_PREFIX + normalized;
        String legacyPrefName = PREF_LEGACY_KEY_PREFIX + normalized;

        // 1. Check encrypted per-origin key first.
        String encrypted = prefs.getString(encPrefName, "");
        if (encrypted != null && !encrypted.isEmpty()) {
            String decrypted = decryptFromStorage(encrypted);
            if (decrypted != null && !decrypted.isEmpty()) {
                return decrypted;
            }
        }

        // 2. Migrate any legacy plaintext per-origin key.
        String legacyPlain = prefs.getString(legacyPrefName, "");
        if (legacyPlain != null && !legacyPlain.isEmpty()) {
            persistOriginKey(encPrefName, legacyPrefName, legacyPlain, true);
            return legacyPlain;
        }

        // 3. One-time migration for already-paired TV upgrading from the legacy hardware-derived key:
        //    ONLY if this exact server address was already saved prior to migration.
        if (!prefs.getBoolean(PREF_LEGACY_HW_MIGRATED, false)) {
            String savedServer = prefs.getString(PREF_SERVER_ADDRESS, "");
            String normalizedSaved = "";
            if (savedServer != null && !savedServer.trim().isEmpty()) {
                try {
                    normalizedSaved = ServerApi.normalize(savedServer);
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (!normalizedSaved.isEmpty() && normalized.equals(normalizedSaved)) {
                String legacyHwKey = legacyHardwareKey();
                if (!legacyHwKey.isEmpty()) {
                    persistOriginKey(encPrefName, legacyPrefName, legacyHwKey, true);
                    return legacyHwKey;
                }
            }
            prefs.edit().putBoolean(PREF_LEGACY_HW_MIGRATED, true).apply();
        }

        // 4. Generate a fresh cryptographically random 256-bit key scoped strictly to this origin.
        String freshKey = generateRandom256BitHex();
        persistOriginKey(encPrefName, legacyPrefName, freshKey, true);
        return freshKey;
    }

    synchronized String rotateDeviceKey(String serverAddress) {
        String normalized = ServerApi.normalize(serverAddress);
        String freshKey = generateRandom256BitHex();
        persistOriginKey(PREF_ENC_KEY_PREFIX + normalized, PREF_LEGACY_KEY_PREFIX + normalized, freshKey, true);
        return freshKey;
    }

    static String pairingCode(String deviceKey) {
        if (deviceKey == null || deviceKey.isEmpty()) return "";
        byte[] hash = sha256Bytes(deviceKey);
        if (hash == null || hash.length < 3) return "";
        return String.format(Locale.US, "%02x%02x%02x",
            hash[0] & 0xFF, hash[1] & 0xFF, hash[2] & 0xFF);
    }

    private String generateRandom256BitHex() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return hexPrefix(bytes, 32);
    }

    private void persistOriginKey(String encPrefName, String legacyPrefName, String plainKey,
            boolean markLegacyMigrated) {
        String stored = encryptForStorage(plainKey);
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString(encPrefName, stored);
        editor.remove(legacyPrefName);
        if (markLegacyMigrated) {
            editor.putBoolean(PREF_LEGACY_HW_MIGRATED, true);
        }
        editor.apply();
    }

    private String encryptForStorage(String plaintext) {
        try {
            SecretKey masterKey = getOrCreateMasterKey();
            if (masterKey != null) {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, masterKey);
                byte[] iv = cipher.getIV();
                byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
                ByteBuffer buf = ByteBuffer.allocate(1 + iv.length + ciphertext.length);
                buf.put((byte) iv.length);
                buf.put(iv);
                buf.put(ciphertext);
                return "v1:" + Base64.encodeToString(buf.array(), Base64.NO_WRAP);
            }
        } catch (Exception error) {
            Log.w(TAG, "KeyStore encryption unavailable on this device: " + error.getMessage());
        }
        return "raw:" + Base64.encodeToString(
            plaintext.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private String decryptFromStorage(String encoded) {
        try {
            if (encoded.startsWith("v1:")) {
                SecretKey masterKey = getOrCreateMasterKey();
                if (masterKey == null) return null;
                byte[] payload = Base64.decode(encoded.substring(3), Base64.NO_WRAP);
                if (payload.length <= GCM_IV_LENGTH + 1) return null;
                int ivLen = payload[0] & 0xFF;
                if (ivLen <= 0 || payload.length <= 1 + ivLen) return null;
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                GCMParameterSpec spec = new GCMParameterSpec(GCM_TAG_BITS, payload, 1, ivLen);
                cipher.init(Cipher.DECRYPT_MODE, masterKey, spec);
                byte[] plain = cipher.doFinal(payload, 1 + ivLen, payload.length - 1 - ivLen);
                return new String(plain, StandardCharsets.UTF_8);
            }
            if (encoded.startsWith("raw:")) {
                byte[] plain = Base64.decode(encoded.substring(4), Base64.NO_WRAP);
                return new String(plain, StandardCharsets.UTF_8);
            }
        } catch (Exception error) {
            Log.w(TAG, "Failed to decrypt device key: " + error.getMessage());
        }
        return null;
    }

    private SecretKey getOrCreateMasterKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(MASTER_KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build();
        generator.init(spec);
        return generator.generateKey();
    }

    private String legacyHardwareKey() {
        String hwId = stableHardwareId();
        if (hwId.isEmpty()) return "";
        String hex = hexPrefix(
            sha256Bytes("familytv:pairkey:v1:" + context.getPackageName() + ":" + hwId), 16);
        if (hex.length() != 32) return "";
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-"
            + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-"
            + hex.substring(20, 32);
    }

    private String stableHardwareId() {
        try {
            String raw = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (raw != null) {
                raw = raw.trim().toLowerCase(Locale.US);
                if (raw.length() >= 8
                        && !"9774d56d682e549c".equals(raw)
                        && !raw.matches("0+")) {
                    return raw;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    private static byte[] sha256Bytes(String text) {
        try {
            return MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            return null;
        }
    }

    private static String hexPrefix(byte[] bytes, int count) {
        if (bytes == null || bytes.length < count) return "";
        StringBuilder out = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            out.append(String.format(Locale.US, "%02x", bytes[i] & 0xFF));
        }
        return out.toString();
    }
}
