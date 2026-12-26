package com.raghudinesht.calculator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.HorizontalScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class MainActivity extends Activity {

    private static final String STATE_EXPR = "state_expr";
    private static final String STATE_RESULT_SHOWN = "state_result_shown";
    private static final String STATE_ERROR_TEXT = "state_error_text";
    private static final String STATE_JUST_EVALUATED = "state_just_evaluated";
    private static final String STATE_SCI_VISIBLE = "state_sci_visible";
    private static final String STATE_USE_DEGREES = "state_use_degrees";

    private TextView tvExpression;
    private TextView tvResult;
    private HorizontalScrollView expressionScroll;
    private View scientificPanel;
    private TextView btnSciToggle;
    private TextView btnDegToggle;
    private HistoryStore historyStore;

    private String expression = "";
    private String errorText = "";
    private boolean justEvaluated = false;
    private boolean sciVisible = false;
    private boolean useDegrees = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_main);

            View root = findViewById(R.id.root_container);
            applyWindowInsets(root);
            configureSystemBars(root);

            historyStore = new HistoryStore(this);
            tvExpression = findViewById(R.id.tv_expression);
            tvResult = findViewById(R.id.tv_result);
            expressionScroll = findViewById(R.id.expression_scroll);
            scientificPanel = findViewById(R.id.scientific_panel);
            btnSciToggle = findViewById(R.id.btn_sci_toggle);
            btnDegToggle = findViewById(R.id.btn_deg_toggle);

            if (savedInstanceState != null) {
                expression = savedInstanceState.getString(STATE_EXPR, "");
                errorText = savedInstanceState.getString(STATE_ERROR_TEXT, "");
                justEvaluated = savedInstanceState.getBoolean(STATE_JUST_EVALUATED, false);
                sciVisible = savedInstanceState.getBoolean(STATE_SCI_VISIBLE, false);
                useDegrees = savedInstanceState.getBoolean(STATE_USE_DEGREES, true);
            }

            wireButtons();
            updateModeChips();
            updateDisplay();
        } catch (Throwable t) {
            showFatalStartupError(t);
        }
    }

    private void showFatalStartupError(Throwable t) {
        TextView tv = new TextView(this);
        tv.setBackgroundColor(0xFF0F1115);
        tv.setTextColor(0xFFFCA5A5);
        tv.setPadding(48, 96, 48, 48);
        tv.setTextSize(13f);
        StringBuilder sb = new StringBuilder("Startup error:\n\n");
        sb.append(t.getClass().getName()).append(": ").append(t.getMessage()).append("\n\n");
        for (StackTraceElement el : t.getStackTrace()) {
            sb.append("at ").append(el.toString()).append("\n");
        }
        tv.setText(sb.toString());
        tv.setTextIsSelectable(true);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setBackgroundColor(0xFF0F1115);
        sv.addView(tv);
        setContentView(sv);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_EXPR, expression);
        outState.putString(STATE_ERROR_TEXT, errorText);
        outState.putBoolean(STATE_JUST_EVALUATED, justEvaluated);
        outState.putBoolean(STATE_SCI_VISIBLE, sciVisible);
        outState.putBoolean(STATE_USE_DEGREES, useDegrees);
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBars(final View root) {
        if (root == null) return;
        root.post(() -> {
            try {
                Window window = getWindow();
                if (window == null) return;
                if (Build.VERSION.SDK_INT < 35) {
                    int bg = getColor(R.color.bg_primary);
                    window.setStatusBarColor(bg);
                    window.setNavigationBarColor(bg);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (Build.VERSION.SDK_INT < 35) {
                        window.setDecorFitsSystemWindows(false);
                    }
                    WindowInsetsController controller = root.getWindowInsetsController();
                    if (controller == null) {
                        controller = window.getInsetsController();
                    }
                    if (controller != null) {
                        controller.setSystemBarsAppearance(0,
                                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    }
                } else {
                    View decor = window.getDecorView();
                    if (decor != null) {
                        decor.setSystemUiVisibility(
                                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
                    }
                }
            } catch (Throwable ignored) {
                // Ignore OEM-specific system bar styling quirks.
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void applyWindowInsets(final View root) {
        if (root == null) return;
        final int baseLeft = root.getPaddingLeft();
        final int baseTop = root.getPaddingTop();
        final int baseRight = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (insets == null) return null;
            int left = 0, top = 0, right = 0, bottom = 0;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
                    if (bars != null) {
                        left = bars.left;
                        top = bars.top;
                        right = bars.right;
                        bottom = bars.bottom;
                    }
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    top = insets.getSystemWindowInsetTop();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                v.setPadding(baseLeft + left, baseTop + top, baseRight + right, baseBottom + bottom);
            } catch (Throwable ignored) {
            }
            return insets;
        });
    }

    private void wireButtons() {
        int[] digitIds = {
                R.id.btn_0, R.id.btn_1, R.id.btn_2, R.id.btn_3, R.id.btn_4,
                R.id.btn_5, R.id.btn_6, R.id.btn_7, R.id.btn_8, R.id.btn_9
        };
        for (int id : digitIds) {
            View v = findViewById(id);
            if (v instanceof TextView) {
                final String digit = ((TextView) v).getText().toString();
                v.setOnClickListener(view -> {
                    haptic(view);
                    appendDigit(digit);
                });
            }
        }

        findViewById(R.id.btn_dot).setOnClickListener(v -> {
            haptic(v);
            appendDecimal();
        });

        bindOperator(R.id.btn_add, "+");
        bindOperator(R.id.btn_sub, "−");
        bindOperator(R.id.btn_mul, "×");
        bindOperator(R.id.btn_div, "÷");

        findViewById(R.id.btn_percent).setOnClickListener(v -> {
            haptic(v);
            appendPercent();
        });

        findViewById(R.id.btn_parens).setOnClickListener(v -> {
            haptic(v);
            appendSmartParen();
        });

        findViewById(R.id.btn_clear).setOnClickListener(v -> {
            haptic(v);
            clearAll();
        });

        View btnBackspace = findViewById(R.id.btn_backspace);
        btnBackspace.setOnClickListener(v -> {
            haptic(v);
            backspace();
        });
        btnBackspace.setOnLongClickListener(v -> {
            haptic(v);
            clearAll();
            return true;
        });

        findViewById(R.id.btn_equals).setOnClickListener(v -> {
            haptic(v);
            evaluateFinal();
        });

        // Scientific buttons
        bindFunction(R.id.btn_sin, "sin(");
        bindFunction(R.id.btn_cos, "cos(");
        bindFunction(R.id.btn_tan, "tan(");
        bindFunction(R.id.btn_ln, "ln(");
        bindFunction(R.id.btn_log, "log(");
        bindFunction(R.id.btn_sqrt, "√(");
        bindConstant(R.id.btn_pi, "π");
        bindConstant(R.id.btn_e, "e");
        bindOperator(R.id.btn_pow, "^");
        findViewById(R.id.btn_fact).setOnClickListener(v -> {
            haptic(v);
            appendFactorial();
        });

        // Header controls
        btnSciToggle.setOnClickListener(v -> {
            haptic(v);
            sciVisible = !sciVisible;
            updateModeChips();
        });

        btnDegToggle.setOnClickListener(v -> {
            haptic(v);
            useDegrees = !useDegrees;
            updateModeChips();
            updateDisplay();
        });

        findViewById(R.id.btn_history).setOnClickListener(v -> {
            haptic(v);
            showHistoryDialog();
        });

        // Long-press result or expression to copy
        View.OnLongClickListener copyListener = v -> {
            CharSequence text = (v == tvResult && tvResult.getText().length() > 0)
                    ? tvResult.getText()
                    : tvExpression.getText();
            if (text != null && text.length() > 0 && !text.toString().equals("0")) {
                copyToClipboard(text.toString());
                haptic(v);
                return true;
            }
            return false;
        };
        tvResult.setOnLongClickListener(copyListener);
        tvExpression.setOnLongClickListener(copyListener);
    }

    private void bindOperator(int id, final String op) {
        View v = findViewById(id);
        if (v != null) {
            v.setOnClickListener(view -> {
                haptic(view);
                appendOperator(op);
            });
        }
    }

    private void bindFunction(int id, final String token) {
        View v = findViewById(id);
        if (v != null) {
            v.setOnClickListener(view -> {
                haptic(view);
                appendFunction(token);
            });
        }
    }

    private void bindConstant(int id, final String token) {
        View v = findViewById(id);
        if (v != null) {
            v.setOnClickListener(view -> {
                haptic(view);
                appendConstant(token);
            });
        }
    }

    private void appendDigit(String digit) {
        clearError();
        if (justEvaluated) {
            expression = "";
            justEvaluated = false;
        }
        expression += digit;
        updateDisplay();
    }

    private void appendConstant(String token) {
        clearError();
        if (justEvaluated) {
            expression = "";
            justEvaluated = false;
        }
        expression += token;
        updateDisplay();
    }

    private void appendFunction(String token) {
        clearError();
        if (justEvaluated) {
            expression = "";
            justEvaluated = false;
        }
        expression += token;
        updateDisplay();
    }

    private void appendDecimal() {
        clearError();
        if (justEvaluated) {
            expression = "0.";
            justEvaluated = false;
            updateDisplay();
            return;
        }
        // Check current number segment for an existing decimal point.
        int i = expression.length() - 1;
        while (i >= 0) {
            char c = expression.charAt(i);
            if (c == '.') {
                return;
            }
            if (!Character.isDigit(c)) {
                break;
            }
            i--;
        }
        if (expression.isEmpty() || !Character.isDigit(expression.charAt(expression.length() - 1))) {
            char last = expression.isEmpty() ? '\0' : expression.charAt(expression.length() - 1);
            if (last == ')' || last == 'π' || last == 'e' || last == '%' || last == '!') {
                expression += "×0.";
            } else {
                expression += "0.";
            }
        } else {
            expression += ".";
        }
        updateDisplay();
    }

    private void appendOperator(String op) {
        clearError();
        justEvaluated = false;

        if (expression.isEmpty()) {
            if ("−".equals(op)) {
                expression = "−";
                updateDisplay();
            }
            return;
        }

        char last = expression.charAt(expression.length() - 1);
        if (last == '(' && "−".equals(op)) {
            expression += "−";
            updateDisplay();
            return;
        }
        if (last == '(') {
            return;
        }

        if (isBinaryOperator(last)) {
            // Avoid wiping a leading unary minus when nothing else is typed.
            if (expression.length() == 1 && last == '−') {
                return;
            }
            expression = expression.substring(0, expression.length() - 1) + op;
        } else {
            expression += op;
        }
        updateDisplay();
    }

    private void appendPercent() {
        clearError();
        justEvaluated = false;
        if (expression.isEmpty()) return;
        char last = expression.charAt(expression.length() - 1);
        if (Character.isDigit(last) || last == ')' || last == 'π' || last == 'e') {
            expression += "%";
            updateDisplay();
        }
    }

    private void appendFactorial() {
        clearError();
        justEvaluated = false;
        if (expression.isEmpty()) return;
        char last = expression.charAt(expression.length() - 1);
        if (Character.isDigit(last) || last == ')' || last == 'π' || last == 'e') {
            expression += "!";
            updateDisplay();
        }
    }

    private void appendSmartParen() {
        clearError();
        if (justEvaluated) {
            expression = "(";
            justEvaluated = false;
            updateDisplay();
            return;
        }

        int openCount = 0;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if (c == '(') openCount++;
            else if (c == ')') openCount--;
        }

        if (expression.isEmpty()) {
            expression += "(";
        } else {
            char last = expression.charAt(expression.length() - 1);
            if (openCount > 0 && (Character.isDigit(last) || last == ')' || last == 'π'
                    || last == 'e' || last == '%' || last == '!')) {
                expression += ")";
            } else {
                expression += "(";
            }
        }
        updateDisplay();
    }

    private void clearAll() {
        expression = "";
        errorText = "";
        justEvaluated = false;
        updateDisplay();
    }

    private void backspace() {
        clearError();
        if (expression.isEmpty()) return;
        justEvaluated = false;

        // Remove whole function prefix like "sin(" or "ln(" in one tap.
        String[] funcPrefixes = {"sin(", "cos(", "tan(", "log(", "ln(", "√("};
        for (String prefix : funcPrefixes) {
            if (expression.endsWith(prefix)) {
                expression = expression.substring(0, expression.length() - prefix.length());
                updateDisplay();
                return;
            }
        }
        expression = expression.substring(0, expression.length() - 1);
        updateDisplay();
    }

    private void evaluateFinal() {
        if (expression.isEmpty()) return;
        ExpressionEvaluator.Result res = ExpressionEvaluator.evaluate(expression, useDegrees);
        if (!res.ok) {
            errorText = res.error;
            justEvaluated = false;
            updateDisplay();
            return;
        }

        String original = expression;
        String formatted = res.formatted;
        historyStore.add(original, formatted);

        // Keep clean plain expression value (no grouping commas) for follow-up ops.
        expression = formatted.replace(",", "");
        errorText = "";
        justEvaluated = true;
        updateDisplay();
    }

    private void clearError() {
        if (!errorText.isEmpty()) {
            errorText = "";
        }
    }

    private boolean isBinaryOperator(char c) {
        return c == '+' || c == '−' || c == '×' || c == '÷' || c == '^';
    }

    private void updateModeChips() {
        scientificPanel.setVisibility(sciVisible ? View.VISIBLE : View.GONE);
        btnSciToggle.setBackgroundResource(sciVisible ? R.drawable.bg_chip_active : R.drawable.bg_chip);
        btnSciToggle.setTextColor(getColor(sciVisible ? R.color.accent_text : R.color.text_secondary));

        btnDegToggle.setText(useDegrees ? R.string.label_deg : R.string.label_rad);
        btnDegToggle.setBackgroundResource(R.drawable.bg_chip);
    }

    private void updateDisplay() {
        tvExpression.setText(expression.isEmpty() ? "0" : formatExpressionForDisplay(expression));
        tvExpression.setTextColor(getColor(expression.isEmpty() ? R.color.text_muted : R.color.text_primary));

        if (!errorText.isEmpty()) {
            tvResult.setText(errorText);
            tvResult.setTextColor(getColor(R.color.color_error));
        } else if (justEvaluated) {
            tvResult.setText("");
        } else {
            String preview = ExpressionEvaluator.preview(expression, useDegrees);
            tvResult.setText(preview != null ? preview : "");
            tvResult.setTextColor(getColor(R.color.text_secondary));
        }

        expressionScroll.post(() -> expressionScroll.fullScroll(View.FOCUS_RIGHT));
    }

    private String formatExpressionForDisplay(String raw) {
        // Light formatting: add commas to plain integer segments >= 4 digits.
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = raw.length();
        while (i < n) {
            char c = raw.charAt(i);
            if (Character.isDigit(c)) {
                int start = i;
                while (i < n && Character.isDigit(raw.charAt(i))) i++;
                // Check if this is immediately after a decimal point.
                boolean isFraction = start > 0 && raw.charAt(start - 1) == '.';
                String digits = raw.substring(start, i);
                if (!isFraction && digits.length() >= 4) {
                    int len = digits.length();
                    for (int j = 0; j < len; j++) {
                        if (j > 0 && (len - j) % 3 == 0) out.append(',');
                        out.append(digits.charAt(j));
                    }
                } else {
                    out.append(digits);
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private void showHistoryDialog() {
        final List<HistoryStore.Entry> entries = historyStore.getAll();
        if (entries.isEmpty()) {
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(R.string.history_title)
                    .setMessage(R.string.history_empty)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }

        CharSequence[] items = new CharSequence[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            HistoryStore.Entry e = entries.get(i);
            items[i] = e.expression + "  =  " + e.result;
        }

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.history_title)
                .setItems(items, (dialog, which) -> {
                    HistoryStore.Entry picked = entries.get(which);
                    expression = picked.result.replace(",", "");
                    errorText = "";
                    justEvaluated = true;
                    updateDisplay();
                })
                .setNeutralButton(R.string.history_clear, (dialog, which) -> {
                    historyStore.clear();
                    Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton(R.string.action_close, null)
                .show();
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Calculator", text));
            Toast.makeText(this, R.string.copied_toast, Toast.LENGTH_SHORT).show();
        }
    }

    private void haptic(View view) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
    }
}
