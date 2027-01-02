package com.raghudinesht.openchat;

/**
 * Pure JVM unit tests for SseParser, MarkdownParser, and ChatHelpers.
 */
public final class OpenChatUnitTests {
    private static int passed = 0;
    private static int failed = 0;

    private static void assertEq(String name, String expected, String actual) {
        if (String.valueOf(expected).equals(String.valueOf(actual))) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + name + "]: expected <" + expected + "> got <" + actual + ">");
        }
    }

    private static void assertTrue(String name, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + name + "]: expected true");
        }
    }

    public static void main(String[] args) {
        testSseParser();
        testMarkdownParser();
        testChatHelpers();
        testWavEncoder();
        testSpeechUtils();

        System.out.println("Tests passed: " + passed + ", failed: " + failed);
        if (failed > 0) System.exit(1);
    }

    private static void testSseParser() {
        assertTrue("blank ignored", SseParser.parseLine("").ignore);
        assertTrue("keepalive ignored", SseParser.parseLine(": OPENROUTER PROCESSING").ignore);
        assertTrue("event line ignored", SseParser.parseLine("event: ping").ignore);
        assertTrue("done marker", SseParser.parseLine("data: [DONE]").done);

        SseParser.Event delta = SseParser.parseLine(
                "data: {\"id\":\"gen-1\",\"choices\":[{\"delta\":{\"content\":\"Hello\\n\\\"world\\\"!\"}}]}");
        assertEq("delta text", "Hello\n\"world\"!", delta.deltaContent);

        SseParser.Event unicode = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hi \\u0041 \\u2014 ok\"}}]}");
        assertEq("unicode escape", "Hi A — ok", unicode.deltaContent);

        SseParser.Event reasoningOnly = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}");
        assertTrue("empty delta ignored", reasoningOnly.ignore);

        SseParser.Event midErr = SseParser.parseLine(
                "data: {\"error\":{\"message\":\"Upstream overloaded\",\"code\":503}}");
        assertEq("mid-stream error", "Upstream overloaded", midErr.errorMessage);

        String errWithMeta = SseParser.extractErrorMessage(
                "{\"error\":{\"message\":\"Provider returned error\",\"metadata\":{\"raw\":\"quota exceeded\"}}}");
        assertEq("nested error metadata", "Provider returned error (quota exceeded)", errWithMeta);

        SseParser.Event reason1 = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"Let me think…\"}}]}");
        assertEq("delta reasoning", "Let me think…", reason1.deltaReasoning);
        assertEq("delta reasoning no content", "null", String.valueOf(reason1.deltaContent));

        SseParser.Event reason2 = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Step 1\"}}]}");
        assertEq("delta reasoning_content", "Step 1", reason2.deltaReasoning);

        SseParser.Event reason3 = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"Analyzing \"}]}}]}");
        assertEq("delta reasoning_details text", "Analyzing ", reason3.deltaReasoning);

        SseParser.Event reasonAndContent = SseParser.parseLine(
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"Hmm\",\"content\":\"Answer\"}}]}");
        assertEq("both reasoning", "Hmm", reasonAndContent.deltaReasoning);
        assertEq("both content", "Answer", reasonAndContent.deltaContent);

        assertTrue("friendly 401", SseParser.friendlyHttpError(401, "").contains("Invalid OpenRouter API key"));
        assertTrue("friendly 402", SseParser.friendlyHttpError(402, "").contains("credits"));
        assertTrue("friendly 429", SseParser.friendlyHttpError(429, "").contains("Rate limit"));
        assertTrue("friendly 503", SseParser.friendlyHttpError(503, "").contains("503"));
    }

    private static void testMarkdownParser() {
        java.util.List<MarkdownParser.Block> blocks = MarkdownParser.parseBlocks(
                "Intro line\n\n```python\ndef hi():\n    return 1\n```\n\n---\n\nOutro");
        assertEq("block count", "4", String.valueOf(blocks.size()));
        assertEq("b0 type", "PROSE", blocks.get(0).type.name());
        assertEq("b0 text", "Intro line", blocks.get(0).content);
        assertEq("b1 type", "CODE", blocks.get(1).type.name());
        assertEq("b1 lang", "python", blocks.get(1).language);
        assertEq("b1 code", "def hi():\n    return 1", blocks.get(1).content);
        assertEq("b2 type", "DIVIDER", blocks.get(2).type.name());
        assertEq("b3 type", "PROSE", blocks.get(3).type.name());
        assertEq("b3 text", "Outro", blocks.get(3).content);

        // Unclosed fence mid-streaming
        java.util.List<MarkdownParser.Block> streaming = MarkdownParser.parseBlocks(
                "Here:\n```kotlin\nval x = 1");
        assertEq("streaming blocks", "2", String.valueOf(streaming.size()));
        assertEq("streaming code lang", "kotlin", streaming.get(1).language);
        assertEq("streaming code content", "val x = 1", streaming.get(1).content);

        // Empty
        assertEq("empty blocks", "0", String.valueOf(MarkdownParser.parseBlocks("").size()));
    }

    private static void testChatHelpers() {
        assertEq("title empty", "New chat", ChatHelpers.deriveTitle("   \n\t "));
        assertEq("title short", "Explain quantum computing", ChatHelpers.deriveTitle("# Explain   quantum\ncomputing"));
        String longTitle = ChatHelpers.deriveTitle(
                "Please write a comprehensive guide comparing SQLite and Postgres indexing strategies for mobile apps");
        assertTrue("title truncated", longTitle.endsWith("…") && longTitle.length() <= 47);

        long now = System.currentTimeMillis();
        assertEq("group today", ChatHelpers.GROUP_TODAY, ChatHelpers.dateGroup(now - 60_000L, now));
        assertEq("group yesterday", ChatHelpers.GROUP_YESTERDAY, ChatHelpers.dateGroup(now - 24L * 3600_000L, now));
        assertEq("group older", ChatHelpers.GROUP_OLDER, ChatHelpers.dateGroup(now - 30L * 86_400_000L, now));

        assertEq("dur sub-sec", "0.4s", ChatHelpers.formatDurationMs(420));
        assertEq("dur sec", "4s", ChatHelpers.formatDurationMs(4_200));
        assertEq("dur min", "1m 15s", ChatHelpers.formatDurationMs(75_000));
        assertEq("rel now", "now", ChatHelpers.relativeTime(now - 10_000L, now));
        assertEq("rel mins", "5m", ChatHelpers.relativeTime(now - 5L * 60_000L, now));
        assertEq("rel hrs", "2h", ChatHelpers.relativeTime(now - 2L * 3_600_000L, now));

        assertEq("mask empty", "", ChatHelpers.maskApiKey(""));
        assertEq("mask short", "••••••••", ChatHelpers.maskApiKey("sk-123"));
        assertEq("mask full", "sk-or-v••••••••9xyz", ChatHelpers.maskApiKey("sk-or-v1-abcdef123456789xyz"));

        assertEq("model claude", "Claude Sonnet 4", ChatHelpers.shortModelName("anthropic/claude-sonnet-4"));
        assertEq("model or free", "OpenRouter Free", ChatHelpers.shortModelName("openrouter/free"));
        assertEq("model or auto", "OpenRouter Auto", ChatHelpers.shortModelName("openrouter/auto"));
        assertEq("model gpt", "GPT 4o Mini", ChatHelpers.shortModelName("openai/gpt-4o-mini"));
        assertEq("model free strip", "Llama 3.3 70b Instruct", ChatHelpers.shortModelName("meta-llama/llama-3.3-70b-instruct:free"));

        assertEq("price free", "FREE", ChatHelpers.formatPricingPerMillion("0", "0"));
        assertEq("price paid", "$3.00 / $15.00 per 1M", ChatHelpers.formatPricingPerMillion("0.000003", "0.000015"));

        assertEq("ctx 1m", "1M ctx", ChatHelpers.formatContextLength(1_000_000));
        assertEq("ctx 200k", "200K ctx", ChatHelpers.formatContextLength(200_000));

        assertEq("greet morning", "Good morning", ChatHelpers.greeting(9));
        assertEq("greet afternoon", "Good afternoon", ChatHelpers.greeting(14));
        assertEq("greet evening", "Good evening", ChatHelpers.greeting(21));
    }

    private static void testWavEncoder() {
        short[] samples = new short[]{0, 1000, -1000, 32767};
        byte[] wav = WavEncoder.encodePcm16Mono(samples, samples.length, 16_000);
        assertEq("wav length", "52", String.valueOf(wav.length));
        assertEq("wav RIFF", "RIFF", new String(wav, 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
        assertEq("wav WAVE", "WAVE", new String(wav, 8, 4, java.nio.charset.StandardCharsets.US_ASCII));
        assertEq("wav fmt", "fmt ", new String(wav, 12, 4, java.nio.charset.StandardCharsets.US_ASCII));
        assertEq("wav data", "data", new String(wav, 36, 4, java.nio.charset.StandardCharsets.US_ASCII));

        int sr = (wav[24] & 0xFF) | ((wav[25] & 0xFF) << 8) | ((wav[26] & 0xFF) << 16) | ((wav[27] & 0xFF) << 24);
        int dataSize = (wav[40] & 0xFF) | ((wav[41] & 0xFF) << 8) | ((wav[42] & 0xFF) << 16) | ((wav[43] & 0xFF) << 24);
        assertEq("wav sample rate", "16000", String.valueOf(sr));
        assertEq("wav data size", "8", String.valueOf(dataSize));

        double rmsZero = WavEncoder.computeRms(new short[]{0, 0, 0}, 3);
        double rmsConst = WavEncoder.computeRms(new short[]{1000, -1000}, 2);
        assertTrue("rms zero", Math.abs(rmsZero) < 0.001);
        assertTrue("rms 1000", Math.abs(rmsConst - 1000.0) < 0.001);
        assertTrue("rms empty", WavEncoder.computeRms(null, 0) == 0.0);
    }

    private static void testSpeechUtils() {
        assertEq("clean speaker tags", "What is attention?",
                SpeechUtils.cleanTranscript("<|speaker:0|> What is attention? [laughter]"));
        assertEq("clean noise only", "", SpeechUtils.cleanTranscript("[silence] ... [noise]"));

        assertEq("md to speech", "Use attention to weigh tokens. I put the code in the chat.",
                SpeechUtils.markdownToSpeech("### **Use** `attention` to weigh tokens.\n```py\nx=1\n```"));
        assertEq("md link stripped", "See OpenRouter for details.",
                SpeechUtils.markdownToSpeech("See [OpenRouter](https://openrouter.ai) for details."));

        assertEq("wake off passthrough", "Explain Bayes theorem",
                SpeechUtils.applyWakePhrase("Explain Bayes theorem", false));
        assertEq("wake on miss", "null",
                String.valueOf(SpeechUtils.applyWakePhrase("Just muttering while reading", true)));
        assertEq("wake on hit", "what is KL divergence?",
                SpeechUtils.applyWakePhrase("Hey OpenChat, what is KL divergence?", true));
        assertEq("wake question hit", "summarize section two",
                SpeechUtils.applyWakePhrase("Question: summarize section two", true));
        assertEq("wake word boundary", "null",
                String.valueOf(SpeechUtils.applyWakePhrase("Questionable idea", true)));
        assertEq("wake phrase only", "null",
                String.valueOf(SpeechUtils.applyWakePhrase("Hey OpenChat!", true)));

        SpeechUtils.SentenceChunker chunker = new SpeechUtils.SentenceChunker();
        java.util.List<String> c1 = chunker.append("Dr. Smith measured 3.14 volts. ");
        assertEq("abbrev and decimal kept intact", "1", String.valueOf(c1.size()));
        assertEq("first sentence", "Dr. Smith measured 3.14 volts.", c1.get(0));
        java.util.List<String> c2 = chunker.append("Then he stopped");
        assertEq("partial buffered", "0", String.valueOf(c2.size()));
        assertEq("flush tail", "Then he stopped", chunker.flush());
    }
}
