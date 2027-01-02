package com.raghudinesht.openchat;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java Markdown block splitter separating prose sections and fenced code blocks.
 * Handles unclosed fenced blocks gracefully for smooth live SSE streaming.
 */
public final class MarkdownParser {

    public enum BlockType {
        PROSE,
        CODE,
        DIVIDER
    }

    public static final class Block {
        public final BlockType type;
        public final String content;
        public final String language;

        public Block(BlockType type, String content, String language) {
            this.type = type;
            this.content = content;
            this.language = language;
        }
    }

    private MarkdownParser() {}

    public static List<Block> parseBlocks(String raw) {
        List<Block> blocks = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return blocks;

        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);

        StringBuilder prose = new StringBuilder();
        StringBuilder code = new StringBuilder();
        boolean inCode = false;
        String codeLang = "";

        for (int idx = 0; idx < lines.length; idx++) {
            String line = lines[idx];
            String trimmed = line.trim();

            if (!inCode) {
                if (trimmed.startsWith("```")) {
                    flushProse(blocks, prose);
                    inCode = true;
                    codeLang = trimmed.substring(3).trim();
                    code.setLength(0);
                } else if (isHorizontalRule(trimmed)) {
                    flushProse(blocks, prose);
                    blocks.add(new Block(BlockType.DIVIDER, "", ""));
                } else {
                    if (prose.length() > 0) prose.append('\n');
                    prose.append(line);
                }
            } else {
                if (trimmed.equals("```") || (trimmed.startsWith("```") && trimmed.length() <= 3)) {
                    blocks.add(new Block(BlockType.CODE, code.toString(), codeLang));
                    code.setLength(0);
                    codeLang = "";
                    inCode = false;
                } else {
                    if (code.length() > 0) code.append('\n');
                    code.append(line);
                }
            }
        }

        if (inCode) {
            // Unclosed fence while streaming: still render neatly as a code card.
            blocks.add(new Block(BlockType.CODE, code.toString(), codeLang));
        } else {
            flushProse(blocks, prose);
        }

        return blocks;
    }

    private static void flushProse(List<Block> blocks, StringBuilder prose) {
        if (prose.length() == 0) return;
        String text = trimBlankEdgeLines(prose.toString());
        if (!text.isEmpty()) {
            blocks.add(new Block(BlockType.PROSE, text, ""));
        }
        prose.setLength(0);
    }

    private static String trimBlankEdgeLines(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == '\n' || s.charAt(start) == ' ' || s.charAt(start) == '\t')) {
            if (s.charAt(start) == '\n') {
                start++;
            } else {
                int nl = s.indexOf('\n', start);
                if (nl >= 0 && s.substring(start, nl).trim().isEmpty()) {
                    start = nl + 1;
                } else {
                    break;
                }
            }
        }
        while (end > start && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
            end--;
        }
        return s.substring(start, end);
    }

    private static boolean isHorizontalRule(String trimmed) {
        if (trimmed.length() < 3) return false;
        char ch = trimmed.charAt(0);
        if (ch != '-' && ch != '*' && ch != '_') return false;
        int count = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == ch) count++;
            else if (c != ' ') return false;
        }
        return count >= 3;
    }
}
