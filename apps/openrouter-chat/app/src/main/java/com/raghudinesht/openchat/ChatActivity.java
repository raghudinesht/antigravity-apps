package com.raghudinesht.openchat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class ChatActivity extends Activity {

    private static final String STATE_CONV_ID = "state_conv_id";
    private static final String STATE_MODEL_ID = "state_model_id";
    private static final String STATE_DRAFT = "state_draft";

    private static final long STREAM_RENDER_INTERVAL_MS = 55L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SecureKeyStore keyStore;
    private ChatDatabase db;

    // Main UI
    private View rootContainer;
    private TextView modelChipText;
    private ScrollView chatScroll;
    private LinearLayout welcomeContainer;
    private TextView welcomeGreeting;
    private LinearLayout noKeyCard;
    private LinearLayout starterChipsContainer;
    private LinearLayout messagesContainer;
    private EditText inputComposer;
    private ImageButton btnSend;
    private View offlineKeyHint;

    // Slide-out History Drawer
    private FrameLayout drawerOverlay;
    private View drawerScrim;
    private LinearLayout drawerPanel;
    private EditText drawerSearch;
    private LinearLayout drawerHistoryList;
    private View drawerKeyDot;
    private TextView drawerKeyStatus;
    private boolean drawerOpen = false;

    // Active state
    private String currentConvId = null;
    private String currentModelId = SecureKeyStore.FALLBACK_DEFAULT_MODEL;
    private List<Models.Message> currentMessages = new ArrayList<>();

    // Streaming state
    private OpenRouterClient.StreamHandle activeStream = null;
    private boolean isStreaming = false;
    private String streamingMessageId = null;
    private LinearLayout streamingContentBox = null;
    private View streamingTypingRow = null;
    private View streamingActionsRow = null;
    private TextView streamingStatusText = null;
    private StringBuilder streamingBuffer = new StringBuilder();
    private boolean streamRenderScheduled = false;
    private Runnable typingAnimator = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_chat);

            rootContainer = findViewById(R.id.root_container);
            applyWindowInsets(rootContainer);
            configureSystemBars(rootContainer);

            keyStore = new SecureKeyStore(this);
            db = new ChatDatabase(this);
            currentModelId = keyStore.getDefaultModel();

            bindViews();
            wireEvents();

            if (savedInstanceState != null) {
                currentConvId = savedInstanceState.getString(STATE_CONV_ID, null);
                String savedModel = savedInstanceState.getString(STATE_MODEL_ID, null);
                if (savedModel != null && !savedModel.isEmpty()) currentModelId = savedModel;
                String draft = savedInstanceState.getString(STATE_DRAFT, "");
                if (!draft.isEmpty()) inputComposer.setText(draft);
            }

            updateModelChip();
            updateComposerButton();
            updateKeyIndicators();

            if (currentConvId != null && db.getConversation(currentConvId) != null) {
                loadConversation(currentConvId, false);
            } else {
                showWelcomeState();
            }
            refreshDrawerHistory("");
        } catch (Throwable t) {
            showFatalStartupError(t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (keyStore == null) return;
        // Reflect any API key or default model updates made in Settings.
        if (currentConvId == null) {
            currentModelId = keyStore.getDefaultModel();
        }
        updateModelChip();
        updateKeyIndicators();
        if (currentMessages.isEmpty()) {
            showWelcomeState();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_CONV_ID, currentConvId);
        outState.putString(STATE_MODEL_ID, currentModelId);
        if (inputComposer != null) {
            outState.putString(STATE_DRAFT, inputComposer.getText().toString());
        }
    }

    @Override
    protected void onDestroy() {
        stopTypingAnimation();
        if (isFinishing() && activeStream != null) {
            activeStream.cancel();
            activeStream = null;
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (drawerOpen) {
            closeDrawer();
            return;
        }
        super.onBackPressed();
    }

    private void bindViews() {
        modelChipText = findViewById(R.id.tv_model_chip);
        chatScroll = findViewById(R.id.chat_scroll);
        welcomeContainer = findViewById(R.id.welcome_container);
        welcomeGreeting = findViewById(R.id.tv_welcome_greeting);
        noKeyCard = findViewById(R.id.no_key_card);
        starterChipsContainer = findViewById(R.id.starter_chips_container);
        messagesContainer = findViewById(R.id.messages_container);
        inputComposer = findViewById(R.id.et_composer);
        btnSend = findViewById(R.id.btn_send);
        offlineKeyHint = findViewById(R.id.tv_no_key_hint);

        drawerOverlay = findViewById(R.id.drawer_overlay);
        drawerScrim = findViewById(R.id.drawer_scrim);
        drawerPanel = findViewById(R.id.drawer_panel);
        drawerSearch = findViewById(R.id.et_drawer_search);
        drawerHistoryList = findViewById(R.id.drawer_history_list);
        drawerKeyDot = findViewById(R.id.drawer_key_dot);
        drawerKeyStatus = findViewById(R.id.tv_drawer_key_status);
    }

    private void wireEvents() {
        findViewById(R.id.btn_menu).setOnClickListener(v -> {
            haptic(v);
            openDrawer();
        });

        findViewById(R.id.btn_new_chat).setOnClickListener(v -> {
            haptic(v);
            startNewChat();
        });

        findViewById(R.id.btn_model_picker).setOnClickListener(v -> {
            haptic(v);
            showModelPickerDialog();
        });

        findViewById(R.id.btn_setup_key).setOnClickListener(v -> {
            haptic(v);
            openSettings();
        });

        btnSend.setOnClickListener(v -> {
            haptic(v);
            if (isStreaming) {
                stopStreaming();
            } else {
                sendCurrentPrompt();
            }
        });

        inputComposer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateComposerButton();
            }
        });

        // Drawer events
        drawerScrim.setOnClickListener(v -> closeDrawer());

        findViewById(R.id.btn_drawer_new_chat).setOnClickListener(v -> {
            haptic(v);
            closeDrawer();
            startNewChat();
        });

        findViewById(R.id.btn_drawer_settings).setOnClickListener(v -> {
            haptic(v);
            closeDrawer();
            openSettings();
        });

        drawerSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                refreshDrawerHistory(s.toString());
            }
        });

        buildStarterChips();
    }

    private void buildStarterChips() {
        starterChipsContainer.removeAllViews();
        String[][] starters = {
                {"Explain clearly", "Explain how HTTPS encryption works in simple terms"},
                {"Write code", "Write a clean Python function to debounce API calls"},
                {"Brainstorm", "Give me 5 creative weekend app ideas for Android"},
                {"Summarize", "What are the key habits of highly effective problem solvers?"}
        };

        for (int i = 0; i < starters.length; i++) {
            final String label = starters[i][0];
            final String prompt = starters[i][1];

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setBackgroundResource(R.drawable.bg_chip_prompt);
            chip.setPadding(dp(16), dp(12), dp(16), dp(12));
            chip.setClickable(true);
            chip.setFocusable(true);

            TextView title = new TextView(this);
            title.setText(label);
            title.setTextColor(getColor(R.color.text_primary));
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            title.setTypeface(null, Typeface.BOLD);

            TextView sub = new TextView(this);
            sub.setText(prompt);
            sub.setTextColor(getColor(R.color.text_secondary));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(2);

            chip.addView(title);
            chip.addView(sub, subLp);
            chip.setOnClickListener(v -> {
                haptic(v);
                inputComposer.setText(prompt);
                inputComposer.setSelection(prompt.length());
                sendCurrentPrompt();
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = dp(8);
            starterChipsContainer.addView(chip, lp);
        }
    }

    private void showWelcomeState() {
        welcomeContainer.setVisibility(View.VISIBLE);
        messagesContainer.setVisibility(View.GONE);
        messagesContainer.removeAllViews();

        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        welcomeGreeting.setText(ChatHelpers.greeting(hour));

        boolean hasKey = keyStore.hasApiKey();
        noKeyCard.setVisibility(hasKey ? View.GONE : View.VISIBLE);
        starterChipsContainer.setVisibility(hasKey ? View.VISIBLE : View.GONE);
    }

    private void startNewChat() {
        if (isStreaming) {
            stopStreaming();
        }
        currentConvId = null;
        currentMessages.clear();
        currentModelId = keyStore.getDefaultModel();
        updateModelChip();
        inputComposer.setText("");
        showWelcomeState();
        refreshDrawerHistory(drawerSearch.getText().toString());
    }

    private void loadConversation(String convId, boolean scrollBottom) {
        if (isStreaming) {
            stopStreaming();
        }
        Models.Conversation conv = db.getConversation(convId);
        if (conv == null) {
            startNewChat();
            return;
        }
        currentConvId = conv.id;
        currentModelId = conv.modelId;
        updateModelChip();

        currentMessages = db.getMessages(conv.id);
        messagesContainer.removeAllViews();

        if (currentMessages.isEmpty()) {
            showWelcomeState();
            return;
        }

        welcomeContainer.setVisibility(View.GONE);
        messagesContainer.setVisibility(View.VISIBLE);

        for (int i = 0; i < currentMessages.size(); i++) {
            Models.Message msg = currentMessages.get(i);
            boolean isLast = (i == currentMessages.size() - 1);
            if (msg.isUser()) {
                addUserMessageView(msg);
            } else {
                addAssistantMessageView(msg, isLast);
            }
        }
        if (scrollBottom) {
            scrollToBottom(true);
        }
        refreshDrawerHistory(drawerSearch.getText().toString());
    }

    private void sendCurrentPrompt() {
        String text = inputComposer.getText().toString().trim();
        if (text.isEmpty()) return;

        if (!keyStore.hasApiKey()) {
            Toast.makeText(this, "Add your OpenRouter API key in Settings first", Toast.LENGTH_SHORT).show();
            openSettings();
            return;
        }

        hideKeyboard();
        inputComposer.setText("");

        if (currentConvId == null) {
            String title = ChatHelpers.deriveTitle(text);
            Models.Conversation conv = db.createConversation(title, currentModelId);
            currentConvId = conv.id;
            refreshDrawerHistory(drawerSearch.getText().toString());
        } else {
            db.updateConversationModel(currentConvId, currentModelId);
        }

        welcomeContainer.setVisibility(View.GONE);
        messagesContainer.setVisibility(View.VISIBLE);

        Models.Message userMsg = db.addMessage(currentConvId, Models.Message.ROLE_USER, text, null, Models.Message.STATUS_OK);
        currentMessages.add(userMsg);
        addUserMessageView(userMsg);

        // Hide regenerate button on previous assistant messages
        hidePreviousRegenerateButtons();

        startAssistantGeneration();
    }

    private void startAssistantGeneration() {
        final String convId = currentConvId;
        final String modelId = currentModelId;
        final String apiKey = keyStore.getApiKey();
        final String sysPrompt = keyStore.getSystemPrompt();

        // Snapshot conversation history (excluding empty/error messages)
        List<Models.Message> requestHistory = new ArrayList<>(currentMessages);

        final Models.Message assistantMsg = db.addMessage(
                convId, Models.Message.ROLE_ASSISTANT, "", modelId, Models.Message.STATUS_STREAMING);
        currentMessages.add(assistantMsg);

        AssistantViews views = addAssistantMessageView(assistantMsg, true);
        streamingMessageId = assistantMsg.id;
        streamingContentBox = views.contentBox;
        streamingTypingRow = views.typingRow;
        streamingActionsRow = views.actionsRow;
        streamingStatusText = views.statusText;
        streamingBuffer.setLength(0);

        streamingTypingRow.setVisibility(View.VISIBLE);
        streamingActionsRow.setVisibility(View.GONE);
        streamingStatusText.setVisibility(View.GONE);
        startTypingAnimation(streamingTypingRow);

        isStreaming = true;
        updateComposerButton();
        scrollToBottom(true);

        activeStream = OpenRouterClient.streamChat(
                apiKey, modelId, sysPrompt, requestHistory,
                new OpenRouterClient.StreamListener() {
                    @Override
                    public void onDelta(final String chunk) {
                        mainHandler.post(() -> {
                            if (!assistantMsg.id.equals(streamingMessageId)) return;
                            if (streamingTypingRow != null && streamingTypingRow.getVisibility() == View.VISIBLE) {
                                stopTypingAnimation();
                                streamingTypingRow.setVisibility(View.GONE);
                            }
                            streamingBuffer.append(chunk);
                            assistantMsg.content = streamingBuffer.toString();
                            scheduleStreamRender();
                        });
                    }

                    @Override
                    public void onComplete(final String fullText) {
                        mainHandler.post(() -> {
                            if (!assistantMsg.id.equals(streamingMessageId)) return;
                            finishStream(assistantMsg, fullText, Models.Message.STATUS_OK, null);
                        });
                    }

                    @Override
                    public void onStopped(final String partialText) {
                        mainHandler.post(() -> {
                            if (!assistantMsg.id.equals(streamingMessageId)) return;
                            finishStream(assistantMsg, partialText, Models.Message.STATUS_STOPPED, "Stopped");
                        });
                    }

                    @Override
                    public void onError(final String message, final String partialText) {
                        mainHandler.post(() -> {
                            if (!assistantMsg.id.equals(streamingMessageId)) return;
                            String status = (partialText != null && !partialText.isEmpty())
                                    ? Models.Message.STATUS_STOPPED
                                    : Models.Message.STATUS_ERROR;
                            String body = (partialText != null && !partialText.isEmpty()) ? partialText : message;
                            finishStream(assistantMsg, body, status, message);
                        });
                    }
                }
        );
    }

    private void scheduleStreamRender() {
        if (streamRenderScheduled) return;
        streamRenderScheduled = true;
        mainHandler.postDelayed(() -> {
            streamRenderScheduled = false;
            if (!isStreaming || streamingContentBox == null) return;
            boolean nearBottom = isNearBottom();
            MarkdownViewBuilder.renderInto(this, streamingContentBox, streamingBuffer.toString(), false);
            if (nearBottom) {
                scrollToBottom(false);
            }
        }, STREAM_RENDER_INTERVAL_MS);
    }

    private void finishStream(Models.Message assistantMsg, String finalText, String status, String note) {
        stopTypingAnimation();
        boolean nearBottom = isNearBottom();

        assistantMsg.content = finalText == null ? "" : finalText;
        assistantMsg.status = status;
        db.updateMessage(assistantMsg.id, assistantMsg.content, status);

        if (streamingTypingRow != null) streamingTypingRow.setVisibility(View.GONE);

        if (streamingContentBox != null) {
            if (Models.Message.STATUS_ERROR.equals(status)) {
                streamingContentBox.removeAllViews();
                TextView errTv = new TextView(this);
                errTv.setText(assistantMsg.content);
                errTv.setTextColor(getColor(R.color.status_error));
                errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
                errTv.setLineSpacing(0f, 1.4f);
                errTv.setBackgroundResource(R.drawable.bg_error_card);
                errTv.setPadding(dp(14), dp(10), dp(14), dp(10));
                errTv.setTextIsSelectable(true);
                streamingContentBox.addView(errTv);
            } else {
                MarkdownViewBuilder.renderInto(this, streamingContentBox, assistantMsg.content, true);
            }
        }

        if (streamingStatusText != null) {
            if (note != null && !note.isEmpty() && !Models.Message.STATUS_ERROR.equals(status)) {
                streamingStatusText.setText(note);
                streamingStatusText.setTextColor(getColor(
                        Models.Message.STATUS_STOPPED.equals(status) && !"Stopped".equals(note)
                                ? R.color.status_error : R.color.text_muted));
                streamingStatusText.setVisibility(View.VISIBLE);
            } else {
                streamingStatusText.setVisibility(View.GONE);
            }
        }

        if (streamingActionsRow != null) {
            streamingActionsRow.setVisibility(View.VISIBLE);
        }

        isStreaming = false;
        activeStream = null;
        streamingMessageId = null;
        streamingContentBox = null;
        streamingTypingRow = null;
        streamingActionsRow = null;
        streamingStatusText = null;
        streamingBuffer.setLength(0);
        streamRenderScheduled = false;

        updateComposerButton();
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (nearBottom) {
            scrollToBottom(false);
        }
    }

    private void stopStreaming() {
        if (activeStream != null) {
            activeStream.cancel();
        }
    }

    private void regenerateLastResponse() {
        if (isStreaming || currentConvId == null || currentMessages.isEmpty()) return;
        if (!keyStore.hasApiKey()) {
            openSettings();
            return;
        }
        Models.Message last = currentMessages.get(currentMessages.size() - 1);
        if (!last.isUser()) {
            db.deleteMessage(last.id);
            currentMessages.remove(currentMessages.size() - 1);
            if (messagesContainer.getChildCount() > 0) {
                messagesContainer.removeViewAt(messagesContainer.getChildCount() - 1);
            }
        }
        if (currentMessages.isEmpty()) return;
        hidePreviousRegenerateButtons();
        startAssistantGeneration();
    }

    private void hidePreviousRegenerateButtons() {
        for (int i = 0; i < messagesContainer.getChildCount(); i++) {
            View child = messagesContainer.getChildAt(i);
            View regen = child.findViewWithTag("regen_btn");
            if (regen != null) regen.setVisibility(View.GONE);
        }
    }

    private void addUserMessageView(final Models.Message msg) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(18);

        int maxWidth = Math.round(getResources().getDisplayMetrics().widthPixels * 0.80f);

        TextView bubble = new TextView(this);
        bubble.setText(msg.content);
        bubble.setTextColor(getColor(R.color.text_primary));
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        bubble.setLineSpacing(0f, 1.38f);
        bubble.setBackgroundResource(R.drawable.bg_user_bubble);
        bubble.setPadding(dp(16), dp(11), dp(16), dp(11));
        bubble.setMaxWidth(maxWidth);
        bubble.setTextIsSelectable(true);
        bubble.setOnLongClickListener(v -> {
            copyText(msg.content, "Message copied");
            haptic(v);
            return true;
        });

        row.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        messagesContainer.addView(row, rowLp);
    }

    private static final class AssistantViews {
        final LinearLayout contentBox;
        final View typingRow;
        final View actionsRow;
        final TextView statusText;

        AssistantViews(LinearLayout contentBox, View typingRow, View actionsRow, TextView statusText) {
            this.contentBox = contentBox;
            this.typingRow = typingRow;
            this.actionsRow = actionsRow;
            this.statusText = statusText;
        }
    }

    private AssistantViews addAssistantMessageView(final Models.Message msg, boolean showRegenerate) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapLp.topMargin = dp(20);

        // Subtle header: terracotta spark + short model name
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View spark = new View(this);
        spark.setBackgroundResource(R.drawable.ic_spark);
        header.addView(spark, new LinearLayout.LayoutParams(dp(15), dp(15)));

        TextView modelLabel = new TextView(this);
        modelLabel.setText(ChatHelpers.shortModelName(msg.modelId));
        modelLabel.setTextColor(getColor(R.color.text_secondary));
        modelLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        modelLabel.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams mlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlLp.leftMargin = dp(7);
        header.addView(modelLabel, mlLp);
        wrap.addView(header);

        // Typing dots placeholder
        LinearLayout typingRow = buildTypingIndicator();
        LinearLayout.LayoutParams typingLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        typingLp.topMargin = dp(10);
        typingRow.setVisibility(View.GONE);
        wrap.addView(typingRow, typingLp);

        // Content container (full editorial width, Claude style)
        LinearLayout contentBox = new LinearLayout(this);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        contentLp.topMargin = dp(8);

        if (Models.Message.STATUS_ERROR.equals(msg.status)) {
            TextView errTv = new TextView(this);
            errTv.setText(msg.content);
            errTv.setTextColor(getColor(R.color.status_error));
            errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            errTv.setLineSpacing(0f, 1.4f);
            errTv.setBackgroundResource(R.drawable.bg_error_card);
            errTv.setPadding(dp(14), dp(10), dp(14), dp(10));
            errTv.setTextIsSelectable(true);
            contentBox.addView(errTv);
        } else if (msg.content != null && !msg.content.isEmpty()) {
            MarkdownViewBuilder.renderInto(this, contentBox, msg.content, true);
        }
        wrap.addView(contentBox, contentLp);

        // Optional status note (e.g., "Stopped")
        TextView statusText = new TextView(this);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        statusText.setTextColor(getColor(R.color.text_muted));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(6);
        if (Models.Message.STATUS_STOPPED.equals(msg.status)) {
            statusText.setText("Stopped");
            statusText.setVisibility(View.VISIBLE);
        } else {
            statusText.setVisibility(View.GONE);
        }
        wrap.addView(statusText, stLp);

        // Subtle action bar: Copy + Regenerate
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(8);

        ImageButton btnCopy = new ImageButton(this);
        btnCopy.setImageResource(R.drawable.ic_copy);
        btnCopy.setBackgroundResource(R.drawable.bg_icon_btn);
        btnCopy.setContentDescription("Copy response");
        btnCopy.setPadding(dp(7), dp(7), dp(7), dp(7));
        btnCopy.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        btnCopy.setOnClickListener(v -> {
            if (msg.content != null && !msg.content.isEmpty()) {
                copyText(msg.content, "Copied");
                haptic(v);
                btnCopy.setImageResource(R.drawable.ic_check);
                btnCopy.postDelayed(() -> btnCopy.setImageResource(R.drawable.ic_copy), 1400);
            }
        });
        actionsRow.addView(btnCopy, new LinearLayout.LayoutParams(dp(32), dp(32)));

        ImageButton btnRegen = new ImageButton(this);
        btnRegen.setTag("regen_btn");
        btnRegen.setImageResource(R.drawable.ic_refresh);
        btnRegen.setBackgroundResource(R.drawable.bg_icon_btn);
        btnRegen.setContentDescription("Regenerate");
        btnRegen.setPadding(dp(7), dp(7), dp(7), dp(7));
        btnRegen.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        btnRegen.setVisibility(showRegenerate ? View.VISIBLE : View.GONE);
        btnRegen.setOnClickListener(v -> {
            haptic(v);
            regenerateLastResponse();
        });
        LinearLayout.LayoutParams rgLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        rgLp.leftMargin = dp(4);
        actionsRow.addView(btnRegen, rgLp);

        wrap.addView(actionsRow, actLp);
        messagesContainer.addView(wrap, wrapLp);

        return new AssistantViews(contentBox, typingRow, actionsRow, statusText);
    }

    private LinearLayout buildTypingIndicator() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < 3; i++) {
            View dot = new View(this);
            dot.setBackgroundResource(R.drawable.bg_typing_dot);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(7), dp(7));
            if (i > 0) lp.leftMargin = dp(5);
            row.addView(dot, lp);
        }
        return row;
    }

    private void startTypingAnimation(final View typingRow) {
        stopTypingAnimation();
        if (!(typingRow instanceof LinearLayout)) return;
        final LinearLayout row = (LinearLayout) typingRow;
        final int[] step = {0};
        typingAnimator = new Runnable() {
            @Override
            public void run() {
                if (row.getVisibility() != View.VISIBLE) return;
                for (int i = 0; i < row.getChildCount(); i++) {
                    View dot = row.getChildAt(i);
                    float target = (i == step[0] % 3) ? 1.0f : 0.28f;
                    dot.animate().alpha(target).setDuration(240).start();
                }
                step[0]++;
                mainHandler.postDelayed(this, 280);
            }
        };
        mainHandler.post(typingAnimator);
    }

    private void stopTypingAnimation() {
        if (typingAnimator != null) {
            mainHandler.removeCallbacks(typingAnimator);
            typingAnimator = null;
        }
    }

    private boolean isNearBottom() {
        if (chatScroll.getChildCount() == 0) return true;
        View content = chatScroll.getChildAt(0);
        int diff = content.getBottom() - (chatScroll.getHeight() + chatScroll.getScrollY());
        return diff <= dp(140);
    }

    private void scrollToBottom(final boolean smooth) {
        chatScroll.post(() -> {
            if (smooth) {
                chatScroll.smoothScrollTo(0, chatScroll.getChildAt(0).getBottom());
            } else {
                chatScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void updateModelChip() {
        modelChipText.setText(ChatHelpers.shortModelName(currentModelId));
    }

    private void updateComposerButton() {
        if (isStreaming) {
            btnSend.setImageResource(R.drawable.ic_stop);
            btnSend.setBackgroundResource(R.drawable.bg_stop);
            btnSend.setEnabled(true);
            btnSend.setContentDescription("Stop generating");
        } else {
            boolean hasText = inputComposer.getText().toString().trim().length() > 0;
            btnSend.setImageResource(R.drawable.ic_send);
            btnSend.setBackgroundResource(hasText ? R.drawable.bg_send_active : R.drawable.bg_send_disabled);
            btnSend.setEnabled(hasText);
            btnSend.setContentDescription("Send message");
        }
    }

    private void updateKeyIndicators() {
        boolean hasKey = keyStore.hasApiKey();
        drawerKeyDot.setBackgroundResource(hasKey ? R.drawable.bg_dot_online : R.drawable.bg_dot_offline);
        drawerKeyStatus.setText(hasKey ? "Key saved locally" : "No API key set");
        offlineKeyHint.setVisibility(hasKey ? View.GONE : View.VISIBLE);
    }

    // --- Slide-out History Drawer ---

    private void openDrawer() {
        if (drawerOpen) return;
        hideKeyboard();
        refreshDrawerHistory(drawerSearch.getText().toString());
        drawerOpen = true;
        drawerOverlay.setVisibility(View.VISIBLE);
        drawerScrim.setAlpha(0f);
        drawerScrim.animate().alpha(1f).setDuration(200).start();
        float width = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : dp(300);
        drawerPanel.setTranslationX(-width);
        drawerPanel.animate()
                .translationX(0f)
                .setDuration(230)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        hideKeyboard();
        drawerOpen = false;
        drawerScrim.animate().alpha(0f).setDuration(180).start();
        float width = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : dp(300);
        drawerPanel.animate()
                .translationX(-width)
                .setDuration(200)
                .withEndAction(() -> {
                    if (!drawerOpen) drawerOverlay.setVisibility(View.GONE);
                })
                .start();
    }

    private void refreshDrawerHistory(String query) {
        drawerHistoryList.removeAllViews();
        List<Models.Conversation> list = db.listConversations(query);

        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(query != null && !query.trim().isEmpty()
                    ? "No matching chats"
                    : "Your chats appear here.\nStored locally on this device.");
            empty.setTextColor(getColor(R.color.text_muted));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            empty.setLineSpacing(0f, 1.4f);
            empty.setPadding(dp(12), dp(24), dp(12), dp(12));
            drawerHistoryList.addView(empty);
            return;
        }

        long now = System.currentTimeMillis();
        Map<String, List<Models.Conversation>> grouped = new LinkedHashMap<>();
        for (Models.Conversation c : list) {
            String bucket = ChatHelpers.dateGroup(c.updatedAt, now);
            List<Models.Conversation> items = grouped.get(bucket);
            if (items == null) {
                items = new ArrayList<>();
                grouped.put(bucket, items);
            }
            items.add(c);
        }

        for (Map.Entry<String, List<Models.Conversation>> entry : grouped.entrySet()) {
            TextView section = new TextView(this);
            section.setText(entry.getKey());
            section.setTextColor(getColor(R.color.text_muted));
            section.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            section.setTypeface(null, Typeface.BOLD);
            section.setLetterSpacing(0.04f);
            section.setPadding(dp(12), dp(14), dp(12), dp(4));
            drawerHistoryList.addView(section);

            for (final Models.Conversation conv : entry.getValue()) {
                boolean active = conv.id.equals(currentConvId);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(active ? R.drawable.bg_drawer_item_active : R.drawable.bg_drawer_item);
                row.setPadding(dp(12), dp(10), dp(6), dp(10));

                TextView titleTv = new TextView(this);
                titleTv.setText(conv.title);
                titleTv.setTextColor(getColor(active ? R.color.text_primary : R.color.text_secondary));
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                titleTv.setMaxLines(1);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                ImageButton moreBtn = new ImageButton(this);
                moreBtn.setImageResource(R.drawable.ic_more);
                moreBtn.setBackgroundResource(R.drawable.bg_icon_btn);
                moreBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
                moreBtn.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
                moreBtn.setContentDescription("Chat options");
                moreBtn.setOnClickListener(v -> showConversationOptions(conv));
                row.addView(moreBtn, new LinearLayout.LayoutParams(dp(30), dp(30)));

                row.setOnClickListener(v -> {
                    haptic(v);
                    closeDrawer();
                    loadConversation(conv.id, true);
                });
                row.setOnLongClickListener(v -> {
                    haptic(v);
                    showConversationOptions(conv);
                    return true;
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(2);
                drawerHistoryList.addView(row, lp);
            }
        }
    }

    private void showConversationOptions(final Models.Conversation conv) {
        String[] opts = {"Rename", "Delete"};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(conv.title)
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        showRenameDialog(conv);
                    } else {
                        confirmDeleteConversation(conv);
                    }
                })
                .show();
    }

    private void showRenameDialog(final Models.Conversation conv) {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setText(conv.title);
        input.setSelection(conv.title.length());
        input.setTextColor(getColor(R.color.text_primary));
        input.setHintTextColor(getColor(R.color.text_muted));
        input.setBackgroundResource(R.drawable.bg_input);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));

        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(dp(20), dp(12), dp(20), dp(4));
        wrap.addView(input);

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Rename chat")
                .setView(wrap)
                .setPositiveButton("Save", (d, w) -> {
                    String newTitle = input.getText().toString().trim();
                    if (!newTitle.isEmpty()) {
                        db.renameConversation(conv.id, newTitle);
                        refreshDrawerHistory(drawerSearch.getText().toString());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDeleteConversation(final Models.Conversation conv) {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Delete chat?")
                .setMessage("This removes \"" + conv.title + "\" permanently from this device.")
                .setPositiveButton("Delete", (d, w) -> {
                    db.deleteConversation(conv.id);
                    if (conv.id.equals(currentConvId)) {
                        startNewChat();
                    } else {
                        refreshDrawerHistory(drawerSearch.getText().toString());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --- Model Picker Dialog ---

    private void showModelPickerDialog() {
        final List<Models.ModelInfo> allModels = new ArrayList<>(keyStore.getCachedModels());
        final boolean[] freeOnly = {false};

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(6));

        // Search input
        final EditText search = new EditText(this);
        search.setHint("Search models or enter custom ID…");
        search.setTextColor(getColor(R.color.text_primary));
        search.setHintTextColor(getColor(R.color.text_muted));
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        search.setSingleLine(true);
        search.setBackgroundResource(R.drawable.bg_input);
        search.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(search);

        // Filter row: Free only toggle + Refresh from OpenRouter
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(8);
        barLp.bottomMargin = dp(8);

        final TextView freeChip = new TextView(this);
        freeChip.setText("Free only");
        freeChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        freeChip.setTextColor(getColor(R.color.text_secondary));
        freeChip.setBackgroundResource(R.drawable.bg_chip);
        freeChip.setPadding(dp(12), dp(6), dp(12), dp(6));
        bar.addView(freeChip);

        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final TextView refreshBtn = new TextView(this);
        refreshBtn.setText("Refresh live list");
        refreshBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        refreshBtn.setTextColor(getColor(R.color.accent));
        refreshBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        refreshBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        bar.addView(refreshBtn);
        root.addView(bar, barLp);

        ScrollView scroll = new ScrollView(this);
        int maxH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.45f);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, scrollLp);

        final AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Choose model")
                .setView(root)
                .setNegativeButton("Close", null)
                .create();

        final Runnable renderModels = () -> {
            listContainer.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.US);
            int shown = 0;

            for (final Models.ModelInfo m : allModels) {
                if (freeOnly[0] && !m.isFree) continue;
                if (!q.isEmpty()
                        && !m.id.toLowerCase(Locale.US).contains(q)
                        && !m.name.toLowerCase(Locale.US).contains(q)) {
                    continue;
                }
                if (shown >= 120) break;
                shown++;

                boolean selected = m.id.equals(currentModelId);
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setBackgroundResource(selected ? R.drawable.bg_drawer_item_active : R.drawable.bg_drawer_item);
                item.setPadding(dp(12), dp(10), dp(12), dp(10));

                LinearLayout top = new LinearLayout(this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);

                TextView nameTv = new TextView(this);
                nameTv.setText(m.shortDisplayName());
                nameTv.setTextColor(getColor(selected ? R.color.accent : R.color.text_primary));
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                nameTv.setTypeface(null, Typeface.BOLD);
                nameTv.setMaxLines(1);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                top.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                if (m.isFree) {
                    TextView badge = new TextView(this);
                    badge.setText("FREE");
                    badge.setTextColor(getColor(R.color.status_ok));
                    badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                    badge.setTypeface(null, Typeface.BOLD);
                    badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                    top.addView(badge);
                }
                item.addView(top);

                String meta = m.id;
                String ctxStr = ChatHelpers.formatContextLength(m.contextLength);
                if (!ctxStr.isEmpty()) meta += "  •  " + ctxStr;
                if (!m.pricingSummary.isEmpty() && !m.isFree) meta += "  •  " + m.pricingSummary;

                TextView idTv = new TextView(this);
                idTv.setText(meta);
                idTv.setTextColor(getColor(R.color.text_muted));
                idTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                idTv.setMaxLines(1);
                idTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                item.addView(idTv);

                item.setOnClickListener(v -> {
                    selectModel(m.id);
                    dialog.dismiss();
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(2);
                listContainer.addView(item, lp);
            }

            // Allow choosing any custom model ID typed by the user.
            if (!q.isEmpty() && q.contains("/")) {
                final String customId = search.getText().toString().trim();
                TextView useCustom = new TextView(this);
                useCustom.setText("Use custom model: " + customId);
                useCustom.setTextColor(getColor(R.color.accent));
                useCustom.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                useCustom.setBackgroundResource(R.drawable.bg_drawer_item);
                useCustom.setPadding(dp(12), dp(12), dp(12), dp(12));
                useCustom.setOnClickListener(v -> {
                    selectModel(customId);
                    dialog.dismiss();
                });
                listContainer.addView(useCustom, 0);
            }

            if (shown == 0 && !q.contains("/")) {
                TextView empty = new TextView(this);
                empty.setText("No matches. Try clearing filters or type a full model ID (provider/model).");
                empty.setTextColor(getColor(R.color.text_muted));
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                empty.setPadding(dp(10), dp(16), dp(10), dp(16));
                listContainer.addView(empty);
            }
        };

        freeChip.setOnClickListener(v -> {
            freeOnly[0] = !freeOnly[0];
            freeChip.setBackgroundResource(freeOnly[0] ? R.drawable.bg_drawer_item_active : R.drawable.bg_chip);
            freeChip.setTextColor(getColor(freeOnly[0] ? R.color.status_ok : R.color.text_secondary));
            renderModels.run();
        });

        refreshBtn.setOnClickListener(v -> {
            refreshBtn.setText("Loading…");
            refreshBtn.setEnabled(false);
            final String apiKey = keyStore.getApiKey();
            new Thread(() -> {
                final OpenRouterClient.ApiResult<List<Models.ModelInfo>> res = OpenRouterClient.fetchModels(apiKey);
                mainHandler.post(() -> {
                    refreshBtn.setText("Refresh live list");
                    refreshBtn.setEnabled(true);
                    if (res.ok && res.data != null && !res.data.isEmpty()) {
                        keyStore.saveCachedModels(res.data);
                        allModels.clear();
                        allModels.addAll(res.data);
                        renderModels.run();
                        Toast.makeText(this, "Loaded " + res.data.size() + " models", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, res.error != null ? res.error : "Failed to load models", Toast.LENGTH_SHORT).show();
                    }
                });
            }).start();
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                renderModels.run();
            }
        });

        renderModels.run();
        dialog.show();
    }

    private void selectModel(String modelId) {
        currentModelId = modelId;
        keyStore.setDefaultModel(modelId);
        if (currentConvId != null) {
            db.updateConversationModel(currentConvId, modelId);
        }
        updateModelChip();
        Toast.makeText(this, "Using " + ChatHelpers.shortModelName(modelId), Toast.LENGTH_SHORT).show();
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void copyText(String text, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("OpenChat", text));
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
    }

    private void haptic(View v) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
    }

    private int dp(int v) {
        return MarkdownViewBuilder.dp(this, v);
    }

    // --- Safe Edge-to-Edge & Keyboard Inset Handling (learned from Calculator v1.0.1!) ---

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
                    if (Build.VERSION.SDK_INT < 35) {
                        window.setDecorFitsSystemWindows(false);
                    }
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

    private void showFatalStartupError(Throwable t) {
        TextView tv = new TextView(this);
        tv.setBackgroundColor(0xFF141413);
        tv.setTextColor(0xFFE06C65);
        tv.setPadding(48, 96, 48, 48);
        tv.setTextSize(13f);
        StringBuilder sb = new StringBuilder("Startup error:\n\n");
        sb.append(t.getClass().getName()).append(": ").append(t.getMessage()).append("\n\n");
        for (StackTraceElement el : t.getStackTrace()) {
            sb.append("at ").append(el.toString()).append("\n");
        }
        tv.setText(sb.toString());
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF141413);
        sv.addView(tv);
        setContentView(sv);
    }
}
