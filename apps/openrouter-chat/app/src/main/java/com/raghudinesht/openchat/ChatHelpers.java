package com.raghudinesht.openchat;

import java.util.Calendar;
import java.util.Locale;

/**
 * Pure Java formatting, grouping, and validation helpers (unit-tested on JVM).
 */
public final class ChatHelpers {

    public static final String GROUP_TODAY = "Today";
    public static final String GROUP_YESTERDAY = "Yesterday";
    public static final String GROUP_LAST_7 = "Previous 7 days";
    public static final String GROUP_OLDER = "Older";

    private ChatHelpers() {}

    /**
     * Generates a clean, compact conversation title from the first user prompt.
     */
    public static String deriveTitle(String prompt) {
        if (prompt == null) return "New chat";
        String cleaned = prompt
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\t', ' ')
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) return "New chat";

        // Strip common leading markdown markers.
        while (cleaned.startsWith("#") || cleaned.startsWith(">") || cleaned.startsWith("- ")) {
            cleaned = cleaned.substring(1).trim();
        }
        if (cleaned.isEmpty()) return "New chat";

        int maxLen = 46;
        if (cleaned.length() <= maxLen) return cleaned;

        int cut = cleaned.lastIndexOf(' ', maxLen);
        if (cut < 20) cut = maxLen;
        return cleaned.substring(0, cut).trim() + "…";
    }

    /**
     * Returns chronological group bucket label relative to nowMs.
     */
    public static String dateGroup(long timestampMs, long nowMs) {
        long startOfToday = startOfDay(nowMs);
        long startOfYesterday = startOfToday - 86_400_000L;
        long startOf7DaysAgo = startOfToday - 6L * 86_400_000L;

        if (timestampMs >= startOfToday) return GROUP_TODAY;
        if (timestampMs >= startOfYesterday) return GROUP_YESTERDAY;
        if (timestampMs >= startOf7DaysAgo) return GROUP_LAST_7;
        return GROUP_OLDER;
    }

    private static long startOfDay(long timeMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(timeMs);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /**
     * Returns a compact friendly greeting based on local hour of day.
     */
    public static String greeting(int hourOfDay) {
        if (hourOfDay < 5) return "Good evening";
        if (hourOfDay < 12) return "Good morning";
        if (hourOfDay < 17) return "Good afternoon";
        return "Good evening";
    }

    /**
     * Masks an API key safely for UI display without exposing secrets.
     */
    public static String maskApiKey(String key) {
        if (key == null) return "";
        String t = key.trim();
        if (t.isEmpty()) return "";
        if (t.length() <= 10) return "••••••••";
        return t.substring(0, Math.min(7, t.length())) + "••••••••" + t.substring(t.length() - 4);
    }

    /**
     * Converts an OpenRouter model ID like "anthropic/claude-sonnet-4" to "Claude Sonnet 4".
     */
    public static String shortModelName(String modelId) {
        if (modelId == null || modelId.trim().isEmpty()) return "Select model";
        String s = modelId.trim();
        if ("openrouter/free".equalsIgnoreCase(s)) return "OpenRouter Free";
        if ("openrouter/auto".equalsIgnoreCase(s)) return "OpenRouter Auto";
        int slash = s.indexOf('/');
        if (slash >= 0 && slash + 1 < s.length()) {
            s = s.substring(slash + 1);
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        String[] parts = s.split("[-_]+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            if (p.equalsIgnoreCase("gpt") || p.equalsIgnoreCase("ai")) {
                sb.append(p.toUpperCase(Locale.US));
            } else {
                sb.append(Character.toUpperCase(p.charAt(0)));
                if (p.length() > 1) sb.append(p.substring(1));
            }
        }
        return sb.length() > 0 ? sb.toString() : modelId;
    }

    /**
     * Formats token price per million tokens concisely.
     */
    public static String formatPricingPerMillion(String promptPricePerToken, String completionPricePerToken) {
        double p = parsePrice(promptPricePerToken);
        double c = parsePrice(completionPricePerToken);
        if (p == 0.0 && c == 0.0) return "FREE";
        if (p < 0 || c < 0) return "";
        return String.format(Locale.US, "$%.2f / $%.2f per 1M", p * 1_000_000.0, c * 1_000_000.0);
    }

    private static double parsePrice(String raw) {
        if (raw == null || raw.trim().isEmpty()) return -1;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static String formatContextLength(int ctx) {
        if (ctx <= 0) return "";
        if (ctx >= 1_000_000) {
            double m = ctx / 1_000_000.0;
            return (m == Math.floor(m))
                    ? String.format(Locale.US, "%.0fM ctx", m)
                    : String.format(Locale.US, "%.1fM ctx", m);
        }
        if (ctx >= 1_000) {
            return (ctx / 1_000) + "K ctx";
        }
        return ctx + " ctx";
    }

    public static String formatDurationMs(long ms) {
        if (ms <= 0) return "";
        if (ms < 1_000) return String.format(Locale.US, "%.1fs", ms / 1000.0);
        long totalSec = Math.round(ms / 1000.0);
        if (totalSec < 60) return totalSec + "s";
        long min = totalSec / 60;
        long sec = totalSec % 60;
        return sec == 0 ? (min + "m") : (min + "m " + sec + "s");
    }

    public static String relativeTime(long timestampMs, long nowMs) {
        long diff = Math.max(0L, nowMs - timestampMs);
        if (diff < 60_000L) return "now";
        if (diff < 3_600_000L) return (diff / 60_000L) + "m";
        if (diff < 86_400_000L) return (diff / 3_600_000L) + "h";
        if (diff < 7L * 86_400_000L) return (diff / 86_400_000L) + "d";
        return "";
    }
}
