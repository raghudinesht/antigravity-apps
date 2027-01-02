package com.raghudinesht.openchat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java helpers for cleaning STT transcripts, stripping Markdown for natural TTS,
 * and optional wake-phrase matching during hands-free desk/study sessions.
 */
public final class SpeechUtils {

    private static final String[] WAKE_PHRASES = {
            "hey openchat",
            "hey open chat",
            "ok openchat",
            "okay openchat",
            "openchat",
            "open chat",
            "question"
    };

    private SpeechUtils() {}

    /**
     * Cleans STT output by removing Fish Audio speaker tags (e.g. <|speaker:0|>) and event cues.
     */
    public static String cleanTranscript(String raw) {
        if (raw == null) return "";
        String s = raw
                .replaceAll("<\\|[^>]*\\|>", " ")
                .replaceAll("\\[(laughter|applause|music|sighs?|cough|silence|noise|inaudible|chuckle|gasp)]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        // Ignore pure punctuation noise
        String alphaNum = s.replaceAll("[^\\p{L}\\p{N}]", "");
        if (alphaNum.isEmpty()) return "";
        return s;
    }

    /**
     * Converts Markdown-formatted assistant text into natural, plain spoken English for TTS.
     */
    public static String markdownToSpeech(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw
                // Replace fenced code blocks with a brief spoken cue
                .replaceAll("(?s)```[a-zA-Z0-9_+\\-]*\\n.*?```", " I put the code in the chat. ")
                // Replace markdown links [label](url) -> label
                .replaceAll("\\[([^\\]]+)]\\(https?://[^)\\s]+\\)", "$1")
                // Drop raw URLs
                .replaceAll("https?://\\S+", "")
                // Strip inline code backticks, bold/italic/strikethrough markers
                .replace("`", "")
                .replace("**", "")
                .replace("__", "")
                .replace("~~", "")
                .replaceAll("(?m)^\\s*#{1,6}\\s+", "")
                .replaceAll("(?m)^\\s*>+\\s*", "")
                .replaceAll("(?m)^\\s*[-*•]+\\s+", "")
                .replaceAll("(?m)^\\s*---+\\s*$", " ")
                // Single asterisks left around words
                .replace("*", "")
                .replaceAll("\\s+", " ")
                .trim();
        return s;
    }

    /**
     * If wakePhraseRequired is true, checks for a leading wake phrase and returns the stripped question
     * (or null if the utterance didn't start with a wake phrase).
     */
    public static String applyWakePhrase(String transcript, boolean wakePhraseRequired) {
        if (transcript == null) return null;
        String cleaned = transcript.trim();
        if (cleaned.isEmpty()) return null;
        if (!wakePhraseRequired) return cleaned;

        String lower = cleaned.toLowerCase(Locale.US);
        // Strip leading filler punctuation
        int lead = 0;
        while (lead < lower.length() && !Character.isLetterOrDigit(lower.charAt(lead))) lead++;
        String norm = lower.substring(lead);
        String orig = cleaned.substring(lead);

        for (String phrase : WAKE_PHRASES) {
            if (norm.startsWith(phrase)) {
                int end = phrase.length();
                // Must be followed by word boundary
                if (end < norm.length() && Character.isLetterOrDigit(norm.charAt(end))) {
                    continue;
                }
                String rest = orig.substring(end).replaceAll("^[,.:;!?\\-\\s]+", "").trim();
                return rest.isEmpty() ? null : rest;
            }
        }
        return null;
    }

    /**
     * Incremental sentence chunker for streaming SSE text -> low-latency sentence-by-sentence TTS.
     */
    public static final class SentenceChunker {
        private final StringBuilder buf = new StringBuilder();
        private static final int MIN_SENTENCE_LEN = 18;
        private static final int MAX_CLAUSE_LEN = 220;

        public List<String> append(String delta) {
            List<String> ready = new ArrayList<>();
            if (delta == null || delta.isEmpty()) return ready;
            buf.append(delta);

            while (true) {
                int cut = findSentenceEnd(buf);
                if (cut < 0) break;
                String sentence = markdownToSpeech(buf.substring(0, cut));
                buf.delete(0, cut);
                if (!sentence.isEmpty()) {
                    ready.add(sentence);
                }
            }
            return ready;
        }

        public String flush() {
            String rest = markdownToSpeech(buf.toString());
            buf.setLength(0);
            return rest;
        }

        public void reset() {
            buf.setLength(0);
        }

        private int findSentenceEnd(StringBuilder sb) {
            int n = sb.length();
            for (int i = 0; i < n; i++) {
                char c = sb.charAt(i);
                if (c == '\n' && i >= MIN_SENTENCE_LEN) {
                    return i + 1;
                }
                if ((c == '.' || c == '?' || c == '!') && i + 1 < n) {
                    char next = sb.charAt(i + 1);
                    if (next == ' ' || next == '\n' || next == '\r') {
                        if (c == '.' && isAbbreviationOrDecimal(sb, i)) {
                            continue;
                        }
                        if (i + 1 >= MIN_SENTENCE_LEN) {
                            return i + 2;
                        }
                    }
                }
            }
            // Fallback: split long run-on sentences at comma/semicolon so speech starts promptly.
            if (n >= MAX_CLAUSE_LEN) {
                for (int i = MAX_CLAUSE_LEN - 1; i >= 80; i--) {
                    char c = sb.charAt(i);
                    if ((c == ',' || c == ';' || c == ':') && i + 1 < n && sb.charAt(i + 1) == ' ') {
                        return i + 2;
                    }
                }
            }
            return -1;
        }

        private boolean isAbbreviationOrDecimal(StringBuilder sb, int dotIdx) {
            // Decimal like 3.14
            if (dotIdx > 0 && dotIdx + 1 < sb.length()
                    && Character.isDigit(sb.charAt(dotIdx - 1))
                    && Character.isDigit(sb.charAt(dotIdx + 1))) {
                return true;
            }
            // Find word preceding dot
            int start = dotIdx - 1;
            while (start >= 0 && Character.isLetter(sb.charAt(start))) start--;
            String word = sb.substring(start + 1, dotIdx).toLowerCase(Locale.US);
            return word.equals("mr") || word.equals("mrs") || word.equals("ms")
                    || word.equals("dr") || word.equals("prof") || word.equals("sr")
                    || word.equals("jr") || word.equals("vs") || word.equals("etc")
                    || word.equals("e.g") || word.equals("i.e") || word.equals("eg")
                    || word.equals("ie") || word.length() == 1;
        }
    }
}
