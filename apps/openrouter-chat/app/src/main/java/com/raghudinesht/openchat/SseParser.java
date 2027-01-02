package com.raghudinesht.openchat;

/**
 * Pure Java parser for OpenRouter Server-Sent Events (SSE) chat completion chunks
 * and JSON error payloads. Zero external dependencies so it is directly JVM-testable.
 */
public final class SseParser {

    public static final class Event {
        public final boolean done;
        public final boolean ignore;
        public final String deltaContent;
        public final String errorMessage;

        private Event(boolean done, boolean ignore, String deltaContent, String errorMessage) {
            this.done = done;
            this.ignore = ignore;
            this.deltaContent = deltaContent;
            this.errorMessage = errorMessage;
        }

        public static Event doneEvent() {
            return new Event(true, false, null, null);
        }

        public static Event ignored() {
            return new Event(false, true, null, null);
        }

        public static Event delta(String text) {
            return new Event(false, false, text, null);
        }

        public static Event error(String message) {
            return new Event(false, false, null, message);
        }
    }

    private SseParser() {}

    /**
     * Parses a single line from an OpenRouter SSE stream.
     */
    public static Event parseLine(String rawLine) {
        if (rawLine == null) return Event.ignored();
        String line = rawLine.trim();
        if (line.isEmpty() || line.startsWith(":")) {
            // Blank delimiter or SSE comment keepalive (e.g. ": OPENROUTER PROCESSING").
            return Event.ignored();
        }
        if (!line.startsWith("data:")) {
            return Event.ignored();
        }
        String payload = line.substring(5).trim();
        if (payload.isEmpty()) {
            return Event.ignored();
        }
        if ("[DONE]".equals(payload)) {
            return Event.doneEvent();
        }

        // Check for mid-stream error object.
        String err = extractErrorMessage(payload);
        if (err != null && !err.isEmpty()) {
            return Event.error(err);
        }

        // Extract choices[0].delta.content (or choices[0].message.content fallback).
        String content = extractNestedString(payload, "delta", "content");
        if (content == null) {
            content = extractNestedString(payload, "message", "content");
        }
        if (content != null && !content.isEmpty()) {
            return Event.delta(content);
        }
        return Event.ignored();
    }

    /**
     * Extracts human-readable error message from an OpenRouter JSON error body.
     */
    public static String extractErrorMessage(String json) {
        if (json == null || json.isEmpty()) return null;
        int errIdx = findKey(json, "error", 0);
        if (errIdx < 0) return null;

        int valStart = skipWhitespace(json, errIdx);
        if (valStart >= json.length()) return null;

        char ch = json.charAt(valStart);
        if (ch == '"') {
            return parseJsonString(json, valStart);
        }
        if (ch == '{') {
            int endObj = findMatchingBrace(json, valStart);
            if (endObj < 0) endObj = json.length();
            String errObj = json.substring(valStart, endObj);

            // Prefer nested metadata.raw if present and concise.
            String msg = extractDirectString(errObj, "message");
            String metaRaw = extractNestedString(errObj, "metadata", "raw");
            if (msg != null && !msg.isEmpty()) {
                if (metaRaw != null && !metaRaw.isEmpty() && !msg.contains(metaRaw) && metaRaw.length() < 160) {
                    return msg + " (" + metaRaw + ")";
                }
                return msg;
            }
            if (metaRaw != null && !metaRaw.isEmpty()) return metaRaw;
            return "OpenRouter returned an error";
        }
        return null;
    }

    /**
     * Maps HTTP status codes to clear user-facing messages.
     */
    public static String friendlyHttpError(int statusCode, String rawBody) {
        String extracted = extractErrorMessage(rawBody);
        switch (statusCode) {
            case 401:
                return extracted != null ? "Invalid API key: " + extracted
                        : "Invalid OpenRouter API key. Check your key in Settings.";
            case 402:
                return extracted != null ? "Insufficient credits: " + extracted
                        : "Insufficient OpenRouter credits. Add credits or choose a free model.";
            case 403:
                return extracted != null ? "Access denied: " + extracted
                        : "Access denied by OpenRouter or the selected model.";
            case 404:
                return extracted != null ? "Model unavailable: " + extracted
                        : "Selected model not found. Pick another model from the switcher.";
            case 429:
                return extracted != null ? "Rate limited: " + extracted
                        : "Rate limit reached. Wait a moment and try again.";
            default:
                if (statusCode >= 500) {
                    return extracted != null ? "Provider error (" + statusCode + "): " + extracted
                            : "OpenRouter / model provider error (HTTP " + statusCode + "). Try again.";
                }
                return extracted != null ? extracted : "Request failed (HTTP " + statusCode + ").";
        }
    }

    static String extractNestedString(String json, String parentKey, String childKey) {
        int searchFrom = 0;
        while (searchFrom < json.length()) {
            int pIdx = findKey(json, parentKey, searchFrom);
            if (pIdx < 0) return null;
            int valStart = skipWhitespace(json, pIdx);
            if (valStart < json.length() && json.charAt(valStart) == '{') {
                int endObj = findMatchingBrace(json, valStart);
                if (endObj < 0) endObj = json.length();
                String sub = json.substring(valStart, endObj);
                String found = extractDirectString(sub, childKey);
                if (found != null) return found;
            }
            searchFrom = valStart + 1;
        }
        return null;
    }

    static String extractDirectString(String json, String key) {
        int depth = 0;
        int i = 0;
        int n = json.length();
        while (i < n) {
            char c = json.charAt(i);
            if (c == '{') {
                depth++;
                i++;
            } else if (c == '}') {
                depth--;
                i++;
            } else if (c == '"') {
                if (depth == 1) {
                    String parsed = parseJsonString(json, i);
                    int afterStr = advancePastString(json, i);
                    int colonIdx = skipWhitespace(json, afterStr);
                    if (colonIdx < n && json.charAt(colonIdx) == ':') {
                        int valStart = skipWhitespace(json, colonIdx + 1);
                        if (key.equals(parsed)) {
                            if (valStart < n && json.charAt(valStart) == '"') {
                                return parseJsonString(json, valStart);
                            }
                            return null;
                        }
                        i = colonIdx + 1;
                        continue;
                    }
                    i = afterStr;
                    continue;
                }
                i = advancePastString(json, i);
            } else {
                i++;
            }
        }
        return null;
    }

    private static int findKey(String json, String key, int from) {
        int i = from;
        int n = json.length();
        while (i < n) {
            int q = json.indexOf('"', i);
            if (q < 0) return -1;
            int end = advancePastString(json, q);
            String token = parseJsonString(json, q);
            int after = skipWhitespace(json, end);
            if (after < n && json.charAt(after) == ':' && key.equals(token)) {
                return after + 1;
            }
            i = end;
        }
        return -1;
    }

    private static int findMatchingBrace(String json, int openIdx) {
        int depth = 0;
        int i = openIdx;
        int n = json.length();
        while (i < n) {
            char c = json.charAt(i);
            if (c == '"') {
                i = advancePastString(json, i);
            } else if (c == '{') {
                depth++;
                i++;
            } else if (c == '}') {
                depth--;
                i++;
                if (depth == 0) return i;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static int skipWhitespace(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
            else break;
        }
        return i;
    }

    private static int advancePastString(String s, int quoteStart) {
        int i = quoteStart + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
            } else if (c == '"') {
                return i + 1;
            } else {
                i++;
            }
        }
        return n;
    }

    static String parseJsonString(String s, int quoteStart) {
        if (quoteStart >= s.length() || s.charAt(quoteStart) != '"') return null;
        StringBuilder sb = new StringBuilder();
        int i = quoteStart + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\' && i + 1 < n) {
                char esc = s.charAt(i + 1);
                i += 2;
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 <= n) {
                            try {
                                int code = Integer.parseInt(s.substring(i, i + 4), 16);
                                sb.append((char) code);
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append("\\u");
                            }
                        } else {
                            sb.append("\\u");
                        }
                        break;
                    default:
                        sb.append(esc);
                        break;
                }
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }
}
