package com.raghudinesht.openchat;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Local-only encrypted API key storage backed by Android Keystore (AES-256-GCM),
 * plus local app preferences (default model, optional system prompt, cached models).
 * Nothing is ever backed up or sent anywhere except openrouter.ai on user requests.
 */
public final class SecureKeyStore {

    private static final String PREFS_NAME = "openchat_local_store";
    private static final String KEY_ALIAS = "openchat_openrouter_key_v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_LEN = 12;

    private static final String PREF_API_KEY_ENC = "api_key_enc";
    private static final String PREF_DEFAULT_MODEL = "default_model";
    private static final String PREF_SYSTEM_PROMPT = "system_prompt";
    private static final String PREF_CACHED_MODELS = "cached_models_json";
    private static final String PREF_MODELS_UPDATED_AT = "cached_models_updated_at";
    private static final String PREF_REASONING_EFFORT = "reasoning_effort";
    private static final String PREF_FREE_ONLY = "models_free_only";
    private static final String PREF_VOICE_ENGINE = "voice_engine";
    private static final String PREF_VOICE_STT_ENGINE = "voice_stt_engine";
    private static final String PREF_VOICE_WAKE_PHRASE = "voice_wake_phrase";
    private static final String PREF_VOICE_STT_MODEL = "voice_stt_model";
    private static final String PREF_VOICE_TTS_MODEL = "voice_tts_model";
    private static final String PREF_VOICE_TTS_VOICE = "voice_tts_voice";
    private static final String PREF_VOICE_AUDIO_CUES = "voice_audio_cues";

    public static final String FALLBACK_DEFAULT_MODEL = "openrouter/free";
    public static final String REASONING_OFF = "off";
    public static final String REASONING_LOW = "low";
    public static final String REASONING_MEDIUM = "medium";
    public static final String REASONING_HIGH = "high";
    public static final String DEFAULT_REASONING_EFFORT = REASONING_MEDIUM;

    public static final String VOICE_ENGINE_OPENROUTER = "openrouter";
    public static final String VOICE_ENGINE_DEVICE = "device";

    private final SharedPreferences prefs;

    public SecureKeyStore(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean hasApiKey() {
        String key = getApiKey();
        return key != null && !key.trim().isEmpty();
    }

    public synchronized boolean saveApiKey(String rawKey) {
        if (rawKey == null || rawKey.trim().isEmpty()) {
            clearApiKey();
            return true;
        }
        String trimmed = rawKey.trim();
        try {
            SecretKey secretKey = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey);
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(trimmed.getBytes(StandardCharsets.UTF_8));

            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);

            String encoded = Base64.encodeToString(combined, Base64.NO_WRAP);
            prefs.edit().putString(PREF_API_KEY_ENC, encoded).apply();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized String getApiKey() {
        String encoded = prefs.getString(PREF_API_KEY_ENC, null);
        if (encoded == null || encoded.isEmpty()) return "";
        try {
            byte[] combined = Base64.decode(encoded, Base64.NO_WRAP);
            if (combined.length <= GCM_IV_LEN) return "";

            byte[] iv = new byte[GCM_IV_LEN];
            byte[] ciphertext = new byte[combined.length - GCM_IV_LEN];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LEN);
            System.arraycopy(combined, GCM_IV_LEN, ciphertext, 0, ciphertext.length);

            SecretKey secretKey = getExistingKey();
            if (secretKey == null) return "";

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(ciphertext);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public synchronized void clearApiKey() {
        prefs.edit().remove(PREF_API_KEY_ENC).apply();
    }

    public String getDefaultModel() {
        String m = prefs.getString(PREF_DEFAULT_MODEL, FALLBACK_DEFAULT_MODEL);
        return (m == null || m.trim().isEmpty()) ? FALLBACK_DEFAULT_MODEL : m.trim();
    }

    public void setDefaultModel(String modelId) {
        if (modelId == null || modelId.trim().isEmpty()) return;
        prefs.edit().putString(PREF_DEFAULT_MODEL, modelId.trim()).apply();
    }

    public String getReasoningEffort() {
        String e = prefs.getString(PREF_REASONING_EFFORT, DEFAULT_REASONING_EFFORT);
        if (REASONING_OFF.equals(e) || REASONING_LOW.equals(e)
                || REASONING_MEDIUM.equals(e) || REASONING_HIGH.equals(e)) {
            return e;
        }
        return DEFAULT_REASONING_EFFORT;
    }

    public void setReasoningEffort(String effort) {
        String normalized = DEFAULT_REASONING_EFFORT;
        if (REASONING_OFF.equals(effort) || REASONING_LOW.equals(effort)
                || REASONING_MEDIUM.equals(effort) || REASONING_HIGH.equals(effort)) {
            normalized = effort;
        }
        prefs.edit().putString(PREF_REASONING_EFFORT, normalized).apply();
    }

    public boolean isModelsFreeOnly() {
        return prefs.getBoolean(PREF_FREE_ONLY, false);
    }

    public void setModelsFreeOnly(boolean freeOnly) {
        prefs.edit().putBoolean(PREF_FREE_ONLY, freeOnly).apply();
    }

    public long getModelsUpdatedAt() {
        return prefs.getLong(PREF_MODELS_UPDATED_AT, 0L);
    }

    public String getVoiceEngine() {
        String v = prefs.getString(PREF_VOICE_ENGINE, VOICE_ENGINE_OPENROUTER);
        return VOICE_ENGINE_DEVICE.equals(v) ? VOICE_ENGINE_DEVICE : VOICE_ENGINE_OPENROUTER;
    }

    public void setVoiceEngine(String engine) {
        prefs.edit().putString(PREF_VOICE_ENGINE,
                VOICE_ENGINE_DEVICE.equals(engine) ? VOICE_ENGINE_DEVICE : VOICE_ENGINE_OPENROUTER).apply();
    }

    public String getVoiceSttEngine() {
        String v = prefs.getString(PREF_VOICE_STT_ENGINE, VOICE_ENGINE_DEVICE);
        return VOICE_ENGINE_OPENROUTER.equals(v) ? VOICE_ENGINE_OPENROUTER : VOICE_ENGINE_DEVICE;
    }

    public void setVoiceSttEngine(String engine) {
        prefs.edit().putString(PREF_VOICE_STT_ENGINE,
                VOICE_ENGINE_OPENROUTER.equals(engine) ? VOICE_ENGINE_OPENROUTER : VOICE_ENGINE_DEVICE).apply();
    }

    public boolean isVoiceWakePhraseEnabled() {
        return prefs.getBoolean(PREF_VOICE_WAKE_PHRASE, false);
    }

    public void setVoiceWakePhraseEnabled(boolean enabled) {
        prefs.edit().putBoolean(PREF_VOICE_WAKE_PHRASE, enabled).apply();
    }

    public boolean isVoiceAudioCuesEnabled() {
        return prefs.getBoolean(PREF_VOICE_AUDIO_CUES, true);
    }

    public void setVoiceAudioCuesEnabled(boolean enabled) {
        prefs.edit().putBoolean(PREF_VOICE_AUDIO_CUES, enabled).apply();
    }

    public String getVoiceSttModel() {
        String s = prefs.getString(PREF_VOICE_STT_MODEL, OpenRouterAudioClient.DEFAULT_STT_MODEL);
        return (s == null || s.trim().isEmpty()) ? OpenRouterAudioClient.DEFAULT_STT_MODEL : s.trim();
    }

    public void setVoiceSttModel(String model) {
        prefs.edit().putString(PREF_VOICE_STT_MODEL,
                (model == null || model.trim().isEmpty()) ? OpenRouterAudioClient.DEFAULT_STT_MODEL : model.trim()).apply();
    }

    public String getVoiceTtsModel() {
        String s = prefs.getString(PREF_VOICE_TTS_MODEL, OpenRouterAudioClient.DEFAULT_TTS_MODEL);
        if (s == null || s.trim().isEmpty() || "heygen/heygen-voice-1-turbo:free".equals(s.trim())) {
            return OpenRouterAudioClient.DEFAULT_TTS_MODEL;
        }
        return s.trim();
    }

    public void setVoiceTtsModel(String model) {
        prefs.edit().putString(PREF_VOICE_TTS_MODEL,
                (model == null || model.trim().isEmpty()) ? OpenRouterAudioClient.DEFAULT_TTS_MODEL : model.trim()).apply();
    }

    public String getVoiceTtsVoice() {
        String s = prefs.getString(PREF_VOICE_TTS_VOICE, OpenRouterAudioClient.DEFAULT_TTS_VOICE);
        if (s == null || "nadine".equalsIgnoreCase(s.trim())) {
            return "";
        }
        return s.trim();
    }

    public void setVoiceTtsVoice(String voice) {
        prefs.edit().putString(PREF_VOICE_TTS_VOICE, voice == null ? "" : voice.trim()).apply();
    }

    public String getSystemPrompt() {
        String s = prefs.getString(PREF_SYSTEM_PROMPT, "");
        return s == null ? "" : s;
    }

    public void setSystemPrompt(String prompt) {
        prefs.edit().putString(PREF_SYSTEM_PROMPT, prompt == null ? "" : prompt.trim()).apply();
    }

    public void saveCachedModels(List<Models.ModelInfo> models) {
        JSONArray arr = new JSONArray();
        for (Models.ModelInfo m : models) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", m.id);
                obj.put("name", m.name);
                obj.put("free", m.isFree);
                obj.put("ctx", m.contextLength);
                obj.put("price", m.pricingSummary);
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        prefs.edit()
                .putString(PREF_CACHED_MODELS, arr.toString())
                .putLong(PREF_MODELS_UPDATED_AT, System.currentTimeMillis())
                .apply();
    }

    public List<Models.ModelInfo> getCachedModels() {
        List<Models.ModelInfo> list = new ArrayList<>();
        String raw = prefs.getString(PREF_CACHED_MODELS, null);
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    String id = obj.optString("id", "");
                    if (id.isEmpty()) continue;
                    list.add(new Models.ModelInfo(
                            id,
                            obj.optString("name", ChatHelpers.shortModelName(id)),
                            obj.optBoolean("free", false),
                            obj.optInt("ctx", 0),
                            obj.optString("price", "")
                    ));
                }
            } catch (JSONException ignored) {
            }
        }
        if (list.isEmpty()) {
            return curatedDefaultModels();
        }
        return list;
    }

    public static List<Models.ModelInfo> curatedDefaultModels() {
        List<Models.ModelInfo> defaults = new ArrayList<>();
        defaults.add(new Models.ModelInfo("openrouter/free", "Free Models Router", true, 200000, "FREE"));
        defaults.add(new Models.ModelInfo("openrouter/auto", "OpenRouter Auto", false, 200000, "Best match"));
        defaults.add(new Models.ModelInfo("anthropic/claude-sonnet-4", "Claude Sonnet 4", false, 200000, "Balanced"));
        defaults.add(new Models.ModelInfo("anthropic/claude-3.5-haiku", "Claude 3.5 Haiku", false, 200000, "Fast"));
        defaults.add(new Models.ModelInfo("openai/gpt-4o-mini", "GPT-4o mini", false, 128000, "Fast"));
        defaults.add(new Models.ModelInfo("google/gemini-2.5-flash", "Gemini 2.5 Flash", false, 1000000, "Fast"));
        defaults.add(new Models.ModelInfo("deepseek/deepseek-chat-v3-0324:free", "DeepSeek V3 (free)", true, 128000, "FREE"));
        defaults.add(new Models.ModelInfo("meta-llama/llama-3.3-70b-instruct:free", "Llama 3.3 70B (free)", true, 128000, "FREE"));
        return defaults;
    }

    private SecretKey getExistingKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) return null;
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }

    private SecretKey getOrCreateKey() throws Exception {
        SecretKey existing = getExistingKey();
        if (existing != null) return existing;

        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        kg.init(spec);
        return kg.generateKey();
    }
}
