package com.hermesvoice.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.hermesvoice.app.core.PlannerApiClient;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypted Keystore AES-256-GCM storage for Bearer keys plus assistant settings. */
public final class SecurePrefs {
    private static final String PREFS_NAME = "hermes_voice_prefs";
    private static final String KEY_ALIAS = "hermes_voice_master_v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final String K_MODE = "mode";
    private static final String K_URL = "base_url";
    private static final String K_SECRET_ENC = "bearer_enc";
    private static final String K_SECRET_IV = "bearer_iv";
    private static final String K_USER_ID = "user_id";
    private static final String K_VOICE = "voice";
    private static final String K_SYS_VOICE = "sys_voice";
    private static final String K_SPEED = "speech_speed";
    private static final String K_ALSO_TG = "also_telegram";
    private static final String K_STT_MODE = "stt_mode";
    private static final String K_LAST_Q = "last_q";
    private static final String K_LAST_A = "last_a";
    private static final String K_LAST_TS = "last_ts";
    private static final String K_PREV_RESP_ID = "prev_resp_id";
    private static final String K_PREV_RESP_TS = "prev_resp_ts";

    public static final String DEFAULT_PLANNER_URL = "";
    public static final String STT_AUTO = "auto";
    public static final String STT_SERVER = "server";

    private final SharedPreferences prefs;

    public SecurePrefs(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getMode() {
        return prefs.getString(K_MODE, PlannerApiClient.MODE_PLANNER);
    }

    public void setMode(String mode) {
        prefs.edit().putString(K_MODE, PlannerApiClient.MODE_HERMES.equals(mode) ? PlannerApiClient.MODE_HERMES : PlannerApiClient.MODE_PLANNER).apply();
    }

    public String getBaseUrl() {
        return prefs.getString(K_URL, DEFAULT_PLANNER_URL);
    }

    public void setBaseUrl(String url) {
        prefs.edit().putString(K_URL, url == null ? "" : url.trim()).apply();
    }

    public String getUserId() {
        return prefs.getString(K_USER_ID, "");
    }

    public void setUserId(String uid) {
        prefs.edit().putString(K_USER_ID, uid == null ? "" : uid.trim()).apply();
    }

    public String getVoice() {
        return prefs.getString(K_VOICE, SpeechPlayer.VOICE_SYSTEM);
    }

    public void setVoice(String voice) {
        prefs.edit().putString(K_VOICE, (voice == null || voice.isEmpty()) ? SpeechPlayer.VOICE_SYSTEM : voice.trim()).apply();
    }

    public String getSystemVoiceName() {
        return prefs.getString(K_SYS_VOICE, "ru-ru-x-ruf-local");
    }

    public void setSystemVoiceName(String name) {
        prefs.edit().putString(K_SYS_VOICE, name == null ? "" : name.trim()).apply();
    }

    public float getSpeechSpeed() {
        return prefs.getFloat(K_SPEED, 1.10f);
    }

    public void setSpeechSpeed(float speed) {
        float c = Math.max(0.75f, Math.min(1.45f, speed));
        prefs.edit().putFloat(K_SPEED, c).apply();
    }

    public boolean isAlsoTelegram() {
        return prefs.getBoolean(K_ALSO_TG, false);
    }

    public void setAlsoTelegram(boolean v) {
        prefs.edit().putBoolean(K_ALSO_TG, v).apply();
    }

    public String getSttMode() {
        return prefs.getString(K_STT_MODE, STT_AUTO);
    }

    public void setSttMode(String mode) {
        prefs.edit().putString(K_STT_MODE, STT_SERVER.equals(mode) ? STT_SERVER : STT_AUTO).apply();
    }

    public String getLastQuestion() { return prefs.getString(K_LAST_Q, ""); }
    public String getLastAnswer() { return prefs.getString(K_LAST_A, ""); }
    public long getLastTimestamp() { return prefs.getLong(K_LAST_TS, 0L); }

    public void saveLastDialogue(String q, String a) {
        prefs.edit()
            .putString(K_LAST_Q, q == null ? "" : q.trim())
            .putString(K_LAST_A, a == null ? "" : a.trim())
            .putLong(K_LAST_TS, System.currentTimeMillis())
            .apply();
    }

    public String getRecentHermesResponseId() {
        long ts = prefs.getLong(K_PREV_RESP_TS, 0L);
        if (System.currentTimeMillis() - ts > 15L * 60L * 1000L) return "";
        return prefs.getString(K_PREV_RESP_ID, "");
    }

    public void saveHermesResponseId(String id) {
        prefs.edit()
            .putString(K_PREV_RESP_ID, id == null ? "" : id.trim())
            .putLong(K_PREV_RESP_TS, System.currentTimeMillis())
            .apply();
    }

    public PlannerApiClient.Config toApiConfig() {
        return new PlannerApiClient.Config(getMode(), getBaseUrl(), getBearerKey(), getUserId());
    }

    public boolean hasBearerKey() {
        return !getBearerKey().isEmpty();
    }

    public void setBearerKey(String secret) {
        String clean = secret == null ? "" : secret.trim();
        if (clean.isEmpty()) {
            prefs.edit().remove(K_SECRET_ENC).remove(K_SECRET_IV).apply();
            return;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey(attempt > 0));
                byte[] iv = cipher.getIV();
                byte[] enc = cipher.doFinal(clean.getBytes(StandardCharsets.UTF_8));
                prefs.edit()
                    .putString(K_SECRET_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(K_SECRET_ENC, Base64.encodeToString(enc, Base64.NO_WRAP))
                    .apply();
                return;
            } catch (Exception e) {
                if (attempt == 1) {
                    throw new IllegalStateException("Keystore encryption failed", e);
                }
            }
        }
    }

    public String getBearerKey() {
        String encB64 = prefs.getString(K_SECRET_ENC, "");
        String ivB64 = prefs.getString(K_SECRET_IV, "");
        if (encB64 == null || encB64.isEmpty() || ivB64 == null || ivB64.isEmpty()) return "";
        try {
            byte[] iv = Base64.decode(ivB64, Base64.NO_WRAP);
            byte[] enc = Base64.decode(encB64, Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(false), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(enc), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static SecretKey getOrCreateSecretKey(boolean forceReset) throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (forceReset && ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS);
        }
        if (!forceReset) {
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }
}
