package com.raghudinesht.openchat;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders assistant Markdown into clean, Claude-inspired editorial Android views.
 * Uses incremental block patching during streaming so completed paragraphs and code
 * cards are NEVER torn down or rebuilt — keeping streaming silky 60fps.
 */
public final class MarkdownViewBuilder {

    private static final Pattern LINK_PATTERN = Pattern.compile("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD_ITALIC = Pattern.compile("\\*\\*\\*(.+?)\\*\\*\\*");
    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*|__(.+?)__");
    private static final Pattern ITALIC = Pattern.compile("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)");
    private static final Pattern STRIKE = Pattern.compile("~~(.+?)~~");
    private static final Pattern ORDERED_LIST = Pattern.compile("^(\\s*)(\\d+)\\.\\s+(.*)$");

    private static final String TAG_PROSE = "prose_view";
    private static final String TAG_CODE_CARD = "code_card";
    private static final String TAG_CODE_TEXT = "code_text";
    private static final String TAG_CODE_LANG = "code_lang";
    private static final String TAG_DIVIDER = "divider_view";

    /**
     * Stateful holder storing the previously rendered block signatures on a container
     * so streaming updates only patch the trailing block in place.
     */
    private static final class BlockHolder {
        final MarkdownParser.BlockType type;
        final String language;
        String content;
        final View rootView;
        final TextView textView;
        final TextView langView;
        final String[] latestCodeRef;

        BlockHolder(MarkdownParser.BlockType type, String language, String content,
                    View rootView, TextView textView, TextView langView, String[] latestCodeRef) {
            this.type = type;
            this.language = language;
            this.content = content;
            this.rootView = rootView;
            this.textView = textView;
            this.langView = langView;
            this.latestCodeRef = latestCodeRef;
        }
    }

    private MarkdownViewBuilder() {}

    /**
     * Incrementally renders markdown into container without removing unchanged views.
     */
    @SuppressWarnings("unchecked")
    public static void renderInto(Context ctx, LinearLayout container, String markdown, boolean selectable) {
        if (markdown == null || markdown.isEmpty()) {
            container.removeAllViews();
            container.setTag(null);
            return;
        }

        List<MarkdownParser.Block> blocks = MarkdownParser.parseBlocks(markdown);
        List<BlockHolder> existing = (container.getTag() instanceof List)
                ? (List<BlockHolder>) container.getTag()
                : new ArrayList<>();

        int gap = dp(ctx, 10);
        int common = Math.min(existing.size(), blocks.size());
        int firstDiff = common;

        // Keep every leading block whose type & language match; patch content in place if changed.
        for (int i = 0; i < common; i++) {
            BlockHolder h = existing.get(i);
            MarkdownParser.Block b = blocks.get(i);
            if (h.type != b.type || (b.type == MarkdownParser.BlockType.CODE && !safeEq(h.language, b.language))) {
                firstDiff = i;
                break;
            }
            if (!safeEq(h.content, b.content)) {
                updateHolderContent(ctx, h, b, selectable);
            } else if (selectable && b.type == MarkdownParser.BlockType.PROSE && h.textView != null && !h.textView.isTextSelectable()) {
                h.textView.setTextIsSelectable(true);
                h.textView.setMovementMethod(LinkMovementMethod.getInstance());
            }
        }

        // Remove only stale trailing views if block structure shrank or switched type.
        for (int i = container.getChildCount() - 1; i >= firstDiff; i--) {
            container.removeViewAt(i);
        }
        while (existing.size() > firstDiff) {
            existing.remove(existing.size() - 1);
        }

        // Append newly started blocks.
        for (int i = firstDiff; i < blocks.size(); i++) {
            MarkdownParser.Block b = blocks.get(i);
            BlockHolder h = createHolder(ctx, b, selectable);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = gap;
            container.addView(h.rootView, lp);
            existing.add(h);
        }

        container.setTag(existing);
    }

    private static void updateHolderContent(Context ctx, BlockHolder h, MarkdownParser.Block b, boolean selectable) {
        h.content = b.content;
        if (b.type == MarkdownParser.BlockType.PROSE && h.textView != null) {
            h.textView.setText(formatProse(ctx, b.content));
            if (selectable && !h.textView.isTextSelectable()) {
                h.textView.setTextIsSelectable(true);
                h.textView.setMovementMethod(LinkMovementMethod.getInstance());
            }
        } else if (b.type == MarkdownParser.BlockType.CODE && h.textView != null) {
            if (h.latestCodeRef != null) h.latestCodeRef[0] = b.content;
            h.textView.setText(b.content);
            if (h.langView != null) {
                h.langView.setText(b.language != null && !b.language.isEmpty() ? b.language : "code");
            }
        }
    }

    private static BlockHolder createHolder(Context ctx, MarkdownParser.Block b, boolean selectable) {
        switch (b.type) {
            case CODE:
                return createCodeCardHolder(ctx, b.language, b.content);
            case DIVIDER: {
                View d = buildDivider(ctx);
                d.setTag(TAG_DIVIDER);
                return new BlockHolder(MarkdownParser.BlockType.DIVIDER, "", "", d, null, null, null);
            }
            default: {
                TextView tv = buildProseView(ctx, b.content, selectable);
                tv.setTag(TAG_PROSE);
                return new BlockHolder(MarkdownParser.BlockType.PROSE, "", b.content, tv, tv, null, null);
            }
        }
    }

    private static View buildDivider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(ctx.getColor(R.color.border_subtle));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1)));
        return v;
    }

    private static TextView buildProseView(Context ctx, String text, boolean selectable) {
        TextView tv = new TextView(ctx);
        tv.setTextColor(ctx.getColor(R.color.text_primary));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setLineSpacing(0f, 1.46f);
        tv.setLinkTextColor(ctx.getColor(R.color.accent));
        tv.setTextIsSelectable(selectable);
        tv.setText(formatProse(ctx, text));
        if (selectable) {
            tv.setMovementMethod(LinkMovementMethod.getInstance());
        }
        return tv;
    }

    private static BlockHolder createCodeCardHolder(final Context ctx, String lang, final String code) {
        final String[] codeRef = new String[]{code == null ? "" : code};

        LinearLayout card = new LinearLayout(ctx);
        card.setTag(TAG_CODE_CARD);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_code_card);

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundResource(R.drawable.bg_code_header);
        header.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));

        TextView langLabel = new TextView(ctx);
        langLabel.setTag(TAG_CODE_LANG);
        langLabel.setText(lang != null && !lang.isEmpty() ? lang : "code");
        langLabel.setTextColor(ctx.getColor(R.color.text_secondary));
        langLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        langLabel.setTypeface(Typeface.MONOSPACE);
        header.addView(langLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView copyBtn = new TextView(ctx);
        copyBtn.setText("Copy");
        copyBtn.setTextColor(ctx.getColor(R.color.text_secondary));
        copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        copyBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        copyBtn.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Code", codeRef[0]));
                Toast.makeText(ctx, "Code copied", Toast.LENGTH_SHORT).show();
                copyBtn.setText("Copied");
                copyBtn.setTextColor(ctx.getColor(R.color.status_ok));
                copyBtn.postDelayed(() -> {
                    copyBtn.setText("Copy");
                    copyBtn.setTextColor(ctx.getColor(R.color.text_secondary));
                }, 1600);
            }
        });
        header.addView(copyBtn);
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView scroll = new HorizontalScrollView(ctx);
        scroll.setHorizontalScrollBarEnabled(false);

        TextView codeView = new TextView(ctx);
        codeView.setTag(TAG_CODE_TEXT);
        codeView.setText(codeRef[0]);
        codeView.setTextColor(ctx.getColor(R.color.text_code));
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setLineSpacing(0f, 1.38f);
        codeView.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 14));
        codeView.setTextIsSelectable(true);

        scroll.addView(codeView);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return new BlockHolder(MarkdownParser.BlockType.CODE, lang, codeRef[0], card, codeView, langLabel, codeRef);
    }

    private static boolean safeEq(String a, String b) {
        if (a == null) return b == null;
        return a.equals(b);
    }

    private static CharSequence formatProse(Context ctx, String raw) {
        int accent = ctx.getColor(R.color.accent);
        int codeBg = ctx.getColor(R.color.inline_code_bg);
        int codeFg = ctx.getColor(R.color.text_code);
        int muted = ctx.getColor(R.color.text_secondary);

        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = raw.split("\n", -1);

        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            String line = lines[i];
            int lineStart = out.length();

            String trimmed = line.trim();
            if (trimmed.startsWith("### ")) {
                appendInline(out, trimmed.substring(4), codeBg, codeFg);
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.06f), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("## ")) {
                appendInline(out, trimmed.substring(3), codeBg, codeFg);
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.16f), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("# ")) {
                appendInline(out, trimmed.substring(2), codeBg, codeFg);
                out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.26f), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("> ")) {
                appendInline(out, trimmed.substring(2), codeBg, codeFg);
                out.setSpan(new QuoteSpan(accent), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(muted), lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new LeadingMarginSpan.Standard(dp(ctx, 14), dp(ctx, 14)),
                        lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                out.append("•  ");
                out.setSpan(new ForegroundColorSpan(accent), lineStart, lineStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                appendInline(out, trimmed.substring(2), codeBg, codeFg);
                out.setSpan(new LeadingMarginSpan.Standard(dp(ctx, 6), dp(ctx, 20)),
                        lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                Matcher ord = ORDERED_LIST.matcher(line);
                if (ord.matches()) {
                    String num = ord.group(2) + ".  ";
                    out.append(num);
                    out.setSpan(new ForegroundColorSpan(muted), lineStart, lineStart + num.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    appendInline(out, ord.group(3), codeBg, codeFg);
                    out.setSpan(new LeadingMarginSpan.Standard(dp(ctx, 4), dp(ctx, 22)),
                            lineStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    appendInline(out, line, codeBg, codeFg);
                }
            }
        }
        return out;
    }

    private static void appendInline(SpannableStringBuilder out, String text, int codeBg, int codeFg) {
        if (text == null || text.isEmpty()) return;
        int start = out.length();
        out.append(text);

        applyPatternReplace(out, start, LINK_PATTERN, (sb, m) -> {
            String label = m.group(1);
            String url = m.group(2);
            int s = m.start();
            sb.replace(s, m.end(), label);
            sb.setSpan(new URLSpan(url), s, s + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });

        applyPatternReplace(out, start, INLINE_CODE, (sb, m) -> {
            String inner = m.group(1);
            int s = m.start();
            sb.replace(s, m.end(), inner);
            int e = s + inner.length();
            sb.setSpan(new TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new BackgroundColorSpan(codeBg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(codeFg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(0.90f), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });

        applyPatternReplace(out, start, BOLD_ITALIC, (sb, m) -> {
            String inner = m.group(1);
            int s = m.start();
            sb.replace(s, m.end(), inner);
            sb.setSpan(new StyleSpan(Typeface.BOLD_ITALIC), s, s + inner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });

        applyPatternReplace(out, start, BOLD, (sb, m) -> {
            String inner = m.group(1) != null ? m.group(1) : m.group(2);
            int s = m.start();
            sb.replace(s, m.end(), inner);
            sb.setSpan(new StyleSpan(Typeface.BOLD), s, s + inner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });

        applyPatternReplace(out, start, STRIKE, (sb, m) -> {
            String inner = m.group(1);
            int s = m.start();
            sb.replace(s, m.end(), inner);
            sb.setSpan(new StrikethroughSpan(), s, s + inner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });

        applyPatternReplace(out, start, ITALIC, (sb, m) -> {
            String inner = m.group(1);
            int s = m.start();
            sb.replace(s, m.end(), inner);
            sb.setSpan(new StyleSpan(Typeface.ITALIC), s, s + inner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        });
    }

    private interface Replacer {
        void apply(SpannableStringBuilder sb, Matcher matcher);
    }

    private static void applyPatternReplace(SpannableStringBuilder sb, int from, Pattern p, Replacer r) {
        String slice = sb.subSequence(from, sb.length()).toString();
        Matcher m = p.matcher(slice);
        List<int[]> ranges = new ArrayList<>();
        while (m.find()) {
            ranges.add(new int[]{from + m.start(), from + m.end()});
        }
        for (int i = ranges.size() - 1; i >= 0; i--) {
            int rs = ranges.get(i)[0];
            int re = ranges.get(i)[1];
            String seg = sb.subSequence(rs, re).toString();
            SpannableStringBuilder tmp = new SpannableStringBuilder(seg);
            Matcher tm = p.matcher(tmp.toString());
            if (tm.matches()) {
                r.apply(tmp, tm);
                sb.replace(rs, re, tmp);
            }
        }
    }

    public static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
