package com.raghudinesht.openchat;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Local-only settings screen for OpenRouter API key (Android Keystore AES-256-GCM),
 * optional system prompt, and local data management.
 */
public class SettingsActivity extends Activity {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SecureKeyStore keyStore;
    private ChatDatabase db;

    private EditText etApiKey;
    private ImageButton btnToggleVisibility;
    private TextView tvKeyState;
    private TextView tvTestStatus;
    private TextView btnTestKey;
    private EditText etSystemPrompt;
    private TextView tvDefaultModel;

    private boolean keyVisible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        View root = findViewById(R.id.settings_root);
        applyWindowInsets(root);
        configureSystemBars(root);

        keyStore = new SecureKeyStore(this);
        db = new ChatDatabase(this);

        etApiKey = findViewById(R.id.et_api_key);
        btnToggleVisibility = findViewById(R.id.btn_toggle_key);
        tvKeyState = findViewById(R.id.tv_key_state);
        tvTestStatus = findViewById(R.id.tv_test_status);
        btnTestKey = findViewById(R.id.btn_test_key);
        etSystemPrompt = findViewById(R.id.et_system_prompt);
        tvDefaultModel = findViewById(R.id.tv_settings_model);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        refreshState();
        etSystemPrompt.setText(keyStore.getSystemPrompt());

        btnToggleVisibility.setOnClickListener(v -> {
            keyVisible = !keyVisible;
            int sel = etApiKey.getSelectionStart();
            etApiKey.setInputType(keyVisible
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (sel >= 0) etApiKey.setSelection(Math.min(sel, etApiKey.getText().length()));
        });

        findViewById(R.id.btn_save_key).setOnClickListener(v -> {
            String raw = etApiKey.getText().toString().trim();
            if (raw.isEmpty()) {
                Toast.makeText(this, "Enter your OpenRouter API key (sk-or-...)", Toast.LENGTH_SHORT).show();
                return;
            }
            hideKeyboard();
            boolean ok = keyStore.saveApiKey(raw);
            if (ok) {
                etApiKey.setText("");
                tvTestStatus.setVisibility(View.GONE);
                refreshState();
                Toast.makeText(this, "API key encrypted & saved locally", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Failed to encrypt key on this device", Toast.LENGTH_LONG).show();
            }
        });

        btnTestKey.setOnClickListener(v -> {
            hideKeyboard();
            String candidate = etApiKey.getText().toString().trim();
            if (candidate.isEmpty()) candidate = keyStore.getApiKey();
            if (candidate.isEmpty()) {
                tvTestStatus.setText("No API key entered or saved yet.");
                tvTestStatus.setTextColor(getColor(R.color.status_error));
                tvTestStatus.setVisibility(View.VISIBLE);
                return;
            }
            btnTestKey.setEnabled(false);
            btnTestKey.setText("Testing…");
            tvTestStatus.setVisibility(View.GONE);

            final String keyToTest = candidate;
            new Thread(() -> {
                final OpenRouterClient.ApiResult<String> res = OpenRouterClient.testApiKey(keyToTest);
                mainHandler.post(() -> {
                    btnTestKey.setEnabled(true);
                    btnTestKey.setText("Test key");
                    tvTestStatus.setText(res.ok ? res.data : res.error);
                    tvTestStatus.setTextColor(getColor(res.ok ? R.color.status_ok : R.color.status_error));
                    tvTestStatus.setVisibility(View.VISIBLE);
                });
            }).start();
        });

        findViewById(R.id.btn_clear_key).setOnClickListener(v -> {
            if (!keyStore.hasApiKey()) return;
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Remove API key?")
                    .setMessage("This deletes your locally stored OpenRouter API key from this device.")
                    .setPositiveButton("Remove", (d, w) -> {
                        keyStore.clearApiKey();
                        etApiKey.setText("");
                        tvTestStatus.setVisibility(View.GONE);
                        refreshState();
                        Toast.makeText(this, "API key removed", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });

        wireReasoningChip(R.id.chip_reason_off, SecureKeyStore.REASONING_OFF);
        wireReasoningChip(R.id.chip_reason_low, SecureKeyStore.REASONING_LOW);
        wireReasoningChip(R.id.chip_reason_med, SecureKeyStore.REASONING_MEDIUM);
        wireReasoningChip(R.id.chip_reason_high, SecureKeyStore.REASONING_HIGH);

        findViewById(R.id.btn_save_prompt).setOnClickListener(v -> {
            hideKeyboard();
            keyStore.setSystemPrompt(etSystemPrompt.getText().toString());
            Toast.makeText(this, "System prompt saved locally", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.btn_clear_history).setOnClickListener(v ->
                new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("Clear all chats?")
                        .setMessage("This permanently deletes all conversations stored on this device. Your API key is kept.")
                        .setPositiveButton("Clear all", (d, w) -> {
                            db.clearAll();
                            Toast.makeText(this, "All chat history cleared", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("Cancel", null)
                        .show());
    }

    private void wireReasoningChip(int id, final String effort) {
        View chip = findViewById(id);
        if (chip != null) {
            chip.setOnClickListener(v -> {
                keyStore.setReasoningEffort(effort);
                updateReasoningChips();
            });
        }
    }

    private void updateReasoningChips() {
        String active = keyStore.getReasoningEffort();
        styleReasoningChip(R.id.chip_reason_off, SecureKeyStore.REASONING_OFF.equals(active));
        styleReasoningChip(R.id.chip_reason_low, SecureKeyStore.REASONING_LOW.equals(active));
        styleReasoningChip(R.id.chip_reason_med, SecureKeyStore.REASONING_MEDIUM.equals(active));
        styleReasoningChip(R.id.chip_reason_high, SecureKeyStore.REASONING_HIGH.equals(active));
    }

    private void styleReasoningChip(int id, boolean selected) {
        TextView tv = findViewById(id);
        if (tv == null) return;
        tv.setBackgroundResource(selected ? R.drawable.bg_think_chip_active : R.drawable.bg_chip);
        tv.setTextColor(getColor(selected ? R.color.accent : R.color.text_secondary));
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (keyStore != null && etSystemPrompt != null) {
            keyStore.setSystemPrompt(etSystemPrompt.getText().toString());
        }
    }

    private void refreshState() {
        String saved = keyStore.getApiKey();
        if (saved != null && !saved.isEmpty()) {
            tvKeyState.setText("Saved locally: " + ChatHelpers.maskApiKey(saved));
            tvKeyState.setTextColor(getColor(R.color.status_ok));
        } else {
            tvKeyState.setText("Not configured yet");
            tvKeyState.setTextColor(getColor(R.color.text_muted));
        }
        String model = keyStore.getDefaultModel();
        tvDefaultModel.setText(ChatHelpers.shortModelName(model) + "  (" + model + ")");
        updateReasoningChips();
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBars(final View root) {
        if (root == null) return;
        root.post(() -> {
            try {
                Window window = getWindow();
                if (window == null) return;
                if (Build.VERSION.SDK_INT < 35) {
                    int bg = getColor(R.color.bg_canvas);
                    window.setStatusBarColor(bg);
                    window.setNavigationBarColor(bg);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false);
                    WindowInsetsController controller = root.getWindowInsetsController();
                    if (controller == null) controller = window.getInsetsController();
                    if (controller != null) {
                        controller.setSystemBarsAppearance(0,
                                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void applyWindowInsets(final View root) {
        if (root == null) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (insets == null) return null;
            try {
                int left = 0, top = 0, right = 0, bottom = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime());
                    if (sys != null) {
                        left = sys.left;
                        top = sys.top;
                        right = sys.right;
                        bottom = sys.bottom;
                    }
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    top = insets.getSystemWindowInsetTop();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                v.setPadding(left, top, right, bottom);
            } catch (Throwable ignored) {
            }
            return insets;
        });
    }
}
