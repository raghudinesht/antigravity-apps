package com.raghudinesht.openchat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal HTTPS-only client for OpenRouter APIs (zero third-party dependencies).
 * Communicates exclusively with https://openrouter.ai/api/v1/.
 */
public final class OpenRouterClient {

    private static final String BASE_URL = "https://openrouter.ai/api/v1";
    private static final String REFERER = "https://github.com/raghudinesht/antigravity-apps";
    private static final String APP_TITLE = "OpenChat";

    public interface StreamListener {
        void onReasoningDelta(String chunk);
        void onDelta(String chunk);
        void onComplete(String fullText, String fullReasoning, long reasoningMs);
        void onStopped(String partialText, String partialReasoning, long reasoningMs);
        void onError(String message, String partialText, String partialReasoning, long reasoningMs);
    }

    public static final class StreamHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile HttpURLConnection connection;

        public void cancel() {
            cancelled.set(true);
            final HttpURLConnection conn = this.connection;
            if (conn != null) {
                new Thread(() -> {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }).start();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public static final class ApiResult<T> {
        public final boolean ok;
        public final T data;
        public final String error;

        public ApiResult(boolean ok, T data, String error) {
            this.ok = ok;
            this.data = data;
            this.error = error;
        }
    }

    private OpenRouterClient() {}

    /**
     * Streams a chat completion response (with optional unified reasoning effort) over SSE.
     */
    public static StreamHandle streamChat(
            final String apiKey,
            final String modelId,
            final String systemPrompt,
            final String reasoningEffort,
            final List<Models.Message> history,
            final StreamListener listener
    ) {
        final StreamHandle handle = new StreamHandle();
        new Thread(() -> {
            StringBuilder fullText = new StringBuilder();
            StringBuilder fullReasoning = new StringBuilder();
            long reasoningStartedAt = 0L;
            long reasoningEndedAt = 0L;
            HttpURLConnection conn = null;
            BufferedReader reader = null;
            try {
                JSONObject body = new JSONObject();
                body.put("model", modelId);
                body.put("stream", true);

                // Attach OpenRouter unified reasoning parameter when user selects low/medium/high.
                if (SecureKeyStore.REASONING_LOW.equals(reasoningEffort)
                        || SecureKeyStore.REASONING_MEDIUM.equals(reasoningEffort)
                        || SecureKeyStore.REASONING_HIGH.equals(reasoningEffort)) {
                    JSONObject reasoningObj = new JSONObject();
                    reasoningObj.put("effort", reasoningEffort);
                    body.put("reasoning", reasoningObj);
                }

                JSONArray msgs = new JSONArray();
                if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
                    JSONObject sys = new JSONObject();
                    sys.put("role", "system");
                    sys.put("content", systemPrompt.trim());
                    msgs.put(sys);
                }
                for (Models.Message m : history) {
                    if (m.content == null || m.content.isEmpty()) continue;
                    if (Models.Message.STATUS_ERROR.equals(m.status)) continue;
                    JSONObject obj = new JSONObject();
                    obj.put("role", m.isUser() ? "user" : "assistant");
                    obj.put("content", m.content);
                    msgs.put(obj);
                }
                body.put("messages", msgs);

                byte[] payloadBytes = body.toString().getBytes(StandardCharsets.UTF_8);

                URL url = new URL(BASE_URL + "/chat/completions");
                conn = (HttpURLConnection) url.openConnection();
                handle.connection = conn;
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(20_000);
                conn.setReadTimeout(120_000);
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("HTTP-Referer", REFERER);
                conn.setRequestProperty("X-Title", APP_TITLE);
                conn.setFixedLengthStreamingMode(payloadBytes.length);

                if (handle.isCancelled()) {
                    listener.onStopped("", "", 0L);
                    return;
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payloadBytes);
                    os.flush();
                }

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String errBody = readAll(conn.getErrorStream());
                    listener.onError(SseParser.friendlyHttpError(code, errBody), "", "", 0L);
                    return;
                }

                InputStream is = conn.getInputStream();
                reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (handle.isCancelled()) {
                        long rMs = calcReasoningMs(reasoningStartedAt, reasoningEndedAt);
                        listener.onStopped(fullText.toString(), fullReasoning.toString(), rMs);
                        return;
                    }
                    SseParser.Event event = SseParser.parseLine(line);
                    if (event.done) {
                        break;
                    }
                    if (event.errorMessage != null) {
                        long rMs = calcReasoningMs(reasoningStartedAt, reasoningEndedAt);
                        listener.onError(event.errorMessage, fullText.toString(), fullReasoning.toString(), rMs);
                        return;
                    }
                    if (!event.ignore) {
                        if (event.deltaReasoning != null && !event.deltaReasoning.isEmpty()) {
                            if (reasoningStartedAt == 0L) {
                                reasoningStartedAt = System.currentTimeMillis();
                            }
                            fullReasoning.append(event.deltaReasoning);
                            listener.onReasoningDelta(event.deltaReasoning);
                        }
                        if (event.deltaContent != null && !event.deltaContent.isEmpty()) {
                            if (reasoningStartedAt > 0L && reasoningEndedAt == 0L) {
                                reasoningEndedAt = System.currentTimeMillis();
                            }
                            fullText.append(event.deltaContent);
                            listener.onDelta(event.deltaContent);
                        }
                    }
                }

                long rMs = calcReasoningMs(reasoningStartedAt, reasoningEndedAt);
                if (handle.isCancelled()) {
                    listener.onStopped(fullText.toString(), fullReasoning.toString(), rMs);
                } else if (fullText.length() == 0 && fullReasoning.length() == 0) {
                    listener.onError("No response received from model. Try again or pick another model.", "", "", 0L);
                } else {
                    listener.onComplete(fullText.toString(), fullReasoning.toString(), rMs);
                }
            } catch (IOException e) {
                long rMs = calcReasoningMs(reasoningStartedAt, reasoningEndedAt);
                if (handle.isCancelled()) {
                    listener.onStopped(fullText.toString(), fullReasoning.toString(), rMs);
                } else {
                    String msg = e.getMessage();
                    if (msg == null || msg.isEmpty()) msg = "Network error. Check your internet connection.";
                    else if (msg.toLowerCase(Locale.US).contains("unable to resolve host")) {
                        msg = "Offline or cannot reach openrouter.ai. Check your connection.";
                    }
                    listener.onError(msg, fullText.toString(), fullReasoning.toString(), rMs);
                }
            } catch (JSONException e) {
                listener.onError("Failed to prepare request: " + e.getMessage(), "", "", 0L);
            } catch (Throwable t) {
                long rMs = calcReasoningMs(reasoningStartedAt, reasoningEndedAt);
                if (handle.isCancelled()) {
                    listener.onStopped(fullText.toString(), fullReasoning.toString(), rMs);
                } else {
                    listener.onError("Unexpected error: " + t.getMessage(), fullText.toString(), fullReasoning.toString(), rMs);
                }
            } finally {
                if (reader != null) {
                    try { reader.close(); } catch (IOException ignored) {}
                }
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }).start();
        return handle;
    }

    private static long calcReasoningMs(long start, long end) {
        if (start <= 0L) return 0L;
        long finish = end > 0L ? end : System.currentTimeMillis();
        return Math.max(0L, finish - start);
    }

    /**
     * Fetches the live OpenRouter model catalog (runs synchronously; call on a worker thread).
     */
    public static ApiResult<List<Models.ModelInfo>> fetchModels(String apiKey) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE_URL + "/models");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(25_000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("HTTP-Referer", REFERER);
            conn.setRequestProperty("X-Title", APP_TITLE);
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new ApiResult<>(false, null, SseParser.friendlyHttpError(code, readAll(conn.getErrorStream())));
            }

            String json = readAll(conn.getInputStream());
            JSONObject root = new JSONObject(json);
            JSONArray data = root.optJSONArray("data");
            if (data == null) {
                return new ApiResult<>(false, null, "Unexpected response from OpenRouter /models.");
            }

            List<Models.ModelInfo> list = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "").trim();
                if (id.isEmpty()) continue;
                String name = item.optString("name", ChatHelpers.shortModelName(id));
                int ctx = item.optInt("context_length", 0);

                JSONObject pricing = item.optJSONObject("pricing");
                String promptPrice = pricing != null ? pricing.optString("prompt", "") : "";
                String compPrice = pricing != null ? pricing.optString("completion", "") : "";
                String summary = ChatHelpers.formatPricingPerMillion(promptPrice, compPrice);
                boolean isFree = "FREE".equals(summary) || id.endsWith(":free");
                if (isFree) summary = "FREE";

                list.add(new Models.ModelInfo(id, name, isFree, ctx, summary));
            }

            Collections.sort(list, (a, b) -> {
                if (a.isFree != b.isFree) return a.isFree ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            });
            return new ApiResult<>(true, list, null);
        } catch (Throwable t) {
            return new ApiResult<>(false, null, "Could not load models: " + friendlyNetError(t));
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Validates an OpenRouter API key via GET /api/v1/key (call on a worker thread).
     */
    public static ApiResult<String> testApiKey(String apiKey) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new ApiResult<>(false, null, "Enter an API key first.");
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE_URL + "/key");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(15_000);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("HTTP-Referer", REFERER);
            conn.setRequestProperty("X-Title", APP_TITLE);

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new ApiResult<>(false, null, SseParser.friendlyHttpError(code, readAll(conn.getErrorStream())));
            }

            String json = readAll(conn.getInputStream());
            JSONObject root = new JSONObject(json);
            JSONObject data = root.optJSONObject("data");
            StringBuilder info = new StringBuilder("Connected to OpenRouter");
            if (data != null) {
                String label = data.optString("label", "");
                if (!label.isEmpty() && !"null".equals(label)) {
                    info.append(" • ").append(label);
                }
                if (data.has("limit_remaining") && !data.isNull("limit_remaining")) {
                    double rem = data.optDouble("limit_remaining", Double.NaN);
                    if (!Double.isNaN(rem)) {
                        info.append(String.format(Locale.US, " • $%.2f remaining", rem));
                    }
                } else if (data.optBoolean("is_free_tier", false)) {
                    info.append(" • Free tier");
                }
            }
            return new ApiResult<>(true, info.toString(), null);
        } catch (Throwable t) {
            return new ApiResult<>(false, null, "Connection failed: " + friendlyNetError(t));
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String friendlyNetError(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isEmpty()) return "Check your internet connection.";
        if (msg.toLowerCase(Locale.US).contains("unable to resolve host")) {
            return "Offline or cannot reach openrouter.ai.";
        }
        return msg;
    }

    private static String readAll(InputStream is) throws IOException {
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
}
