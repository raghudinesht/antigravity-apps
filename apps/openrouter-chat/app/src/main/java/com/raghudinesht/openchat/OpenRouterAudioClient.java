package com.raghudinesht.openchat;

import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * HTTPS-only client for OpenRouter dedicated Speech-to-Text (/audio/transcriptions)
 * and Text-to-Speech (/audio/speech) endpoints. Zero third-party dependencies.
 */
public final class OpenRouterAudioClient {

    private static final String BASE_URL = "https://openrouter.ai/api/v1";
    private static final String REFERER = "https://github.com/raghudinesht/antigravity-apps";
    private static final String APP_TITLE = "OpenChat";

    public static final String DEFAULT_STT_MODEL = "fish-audio/transcribe-2-pro:free";
    public static final String DEFAULT_TTS_MODEL = "heygen/heygen-voice-1-turbo:free";
    public static final String DEFAULT_TTS_VOICE = "nadine";

    private OpenRouterAudioClient() {}

    /**
     * Transcribes WAV audio bytes via POST /api/v1/audio/transcriptions.
     */
    public static OpenRouterClient.ApiResult<String> transcribeWav(
            String apiKey, String sttModel, byte[] wavBytes) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new OpenRouterClient.ApiResult<>(false, null, "Missing OpenRouter API key.");
        }
        if (wavBytes == null || wavBytes.length <= 44) {
            return new OpenRouterClient.ApiResult<>(false, null, "Empty audio.");
        }
        HttpURLConnection conn = null;
        try {
            String model = (sttModel == null || sttModel.trim().isEmpty())
                    ? DEFAULT_STT_MODEL : sttModel.trim();
            String base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP);

            JSONObject inputAudio = new JSONObject();
            inputAudio.put("data", base64Audio);
            inputAudio.put("format", "wav");

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("input_audio", inputAudio);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            URL url = new URL(BASE_URL + "/audio/transcriptions");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(45_000);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("HTTP-Referer", REFERER);
            conn.setRequestProperty("X-Title", APP_TITLE);
            conn.setFixedLengthStreamingMode(payload.length);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new OpenRouterClient.ApiResult<>(false, null,
                        SseParser.friendlyHttpError(code, readString(conn.getErrorStream())));
            }

            String json = readString(conn.getInputStream());
            JSONObject root = new JSONObject(json);
            String text = SpeechUtils.cleanTranscript(root.optString("text", ""));
            return new OpenRouterClient.ApiResult<>(true, text, null);
        } catch (Throwable t) {
            return new OpenRouterClient.ApiResult<>(false, null,
                    t.getMessage() != null ? t.getMessage() : "STT request failed.");
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Synthesizes speech MP3 bytes via POST /api/v1/audio/speech.
     */
    public static OpenRouterClient.ApiResult<byte[]> synthesizeSpeechMp3(
            String apiKey, String ttsModel, String voice, String text) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new OpenRouterClient.ApiResult<>(false, null, "Missing OpenRouter API key.");
        }
        if (text == null || text.trim().isEmpty()) {
            return new OpenRouterClient.ApiResult<>(false, null, "Empty text.");
        }
        HttpURLConnection conn = null;
        try {
            String model = (ttsModel == null || ttsModel.trim().isEmpty())
                    ? DEFAULT_TTS_MODEL : ttsModel.trim();
            String safeVoice = (voice == null || voice.trim().isEmpty())
                    ? DEFAULT_TTS_VOICE : voice.trim();

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("input", text.trim());
            body.put("voice", safeVoice);
            body.put("response_format", "mp3");

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            URL url = new URL(BASE_URL + "/audio/speech");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(35_000);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("HTTP-Referer", REFERER);
            conn.setRequestProperty("X-Title", APP_TITLE);
            conn.setFixedLengthStreamingMode(payload.length);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new OpenRouterClient.ApiResult<>(false, null,
                        SseParser.friendlyHttpError(code, readString(conn.getErrorStream())));
            }

            byte[] audio = readBytes(conn.getInputStream());
            if (audio.length == 0) {
                return new OpenRouterClient.ApiResult<>(false, null, "Empty audio returned.");
            }
            return new OpenRouterClient.ApiResult<>(true, audio, null);
        } catch (Throwable t) {
            return new OpenRouterClient.ApiResult<>(false, null,
                    t.getMessage() != null ? t.getMessage() : "TTS request failed.");
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String readString(InputStream is) throws IOException {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static byte[] readBytes(InputStream is) throws IOException {
        if (is == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
