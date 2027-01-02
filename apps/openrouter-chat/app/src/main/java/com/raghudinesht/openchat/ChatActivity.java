package com.raghudinesht.openchat;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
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
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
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
import java.util.concurrent.atomic.AtomicBoolean;

public class ChatActivity extends Activity implements VoiceCallService.Listener {

    private static final String STATE_CONV_ID = "state_conv_id";
    private static final String STATE_MODEL_ID = "state_model_id";
    private static final String STATE_DRAFT = "state_draft";

    private static final int REQ_VOICE_PERMS = 901;

    private static final long MODEL_STALE_ON_LAUNCH_MS = 6L * 3_600_000L; // 6 hours
    private static final long MODEL_STALE_ON_PICKER_MS = 5L * 60_000L;    // 5 minutes

    private interface ModelRefreshListener {
        void onUpdated(List<Models.ModelInfo> newModels);
        void onFinished();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Choreographer choreographer = Choreographer.getInstance();
    private final AtomicBoolean modelRefreshInFlight = new AtomicBoolean(false);
    private final List<ModelRefreshListener> modelRefreshListeners = new ArrayList<>();

    private SecureKeyStore keyStore;
    private ChatDatabase db;

    // Main UI
    private SwipeDrawerLayout rootLayout;
    private TextView modelChipText;
    private ScrollView chatScroll;
    private LinearLayout welcomeContainer;
    private TextView welcomeGreeting;
    private LinearLayout noKeyCard;
    private LinearLayout starterChipsContainer;
    private LinearLayout messagesContainer;
    private View composerOuter;
    private EditText inputComposer;
    private ImageButton btnVoiceMode;
    private ImageButton btnSend;
    private View btnThinkToggle;
    private ImageView ivThinkIcon;
    private TextView tvThinkLabel;
    private View offlineKeyHint;
    private ImageButton btnScrollBottom;

    // Integrated Voice Chat Sheet & Focus Mode UI
    private View voiceDock;
    private TextView tvVoiceNotice;
    private VoiceOrbView voiceOrb;
    private VoiceWaveformView voiceWaveform;
    private TextView tvVoiceStatus;
    private TextView tvVoiceChatLabel;
    private TextView tvVoicePartial;
    private View btnVoiceMute;
    private ImageView ivVoiceMute;
    private TextView tvVoiceMuteLabel;
    private View btnVoiceSend;
    private View btnVoiceInterrupt;

    private View voiceFocusOverlay;
    private VoiceOrbView focusVoiceOrb;
    private VoiceWaveformView focusVoiceWaveform;
    private TextView tvFocusStatus;
    private TextView tvFocusChatLabel;
    private TextView tvFocusPartial;
    private TextView tvFocusNotice;
    private ImageButton btnFocusMute;
    private TextView tvFocusMuteLabel;
    private ImageButton btnFocusAction;
    private TextView tvFocusActionLabel;
    private VoiceCallService.State lastVoiceState = VoiceCallService.State.IDLE;

    // Drawer Views
    private EditText drawerSearch;
    private LinearLayout drawerHistoryList;
    private View drawerKeyDot;
    private TextView drawerKeyStatus;

    // Active state
    private String currentConvId = null;
    private String currentModelId = SecureKeyStore.FALLBACK_DEFAULT_MODEL;
    private List<Models.Message> currentMessages = new ArrayList<>();
    private boolean userScrolledUp = false;
    private int lastKeyboardInset = 0;

    // Smooth vsync-paced streaming state
    private OpenRouterClient.StreamHandle activeStream = null;
    private boolean isStreaming = false;
    private Models.Message streamingMsgObj = null;
    private AssistantViews streamingViews = null;
    private final StringBuilder rawContentBuffer = new StringBuilder();
    private final StringBuilder rawReasoningBuffer = new StringBuilder();
    private int displayedContentLen = 0;
    private int displayedReasoningLen = 0;
    private boolean frameCallbackActive = false;
    private boolean streamFinishedPending = false;
    private String pendingFinishStatus = null;
    private String pendingFinishNote = null;
    private long pendingReasoningMs = 0L;
    private long liveReasoningStartMs = 0L;
    private boolean reasoningCollapsedOnContent = false;
    private Runnable typingAnimator = null;
    private Runnable thinkingTimer = null;

    private final Choreographer.FrameCallback streamFrameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameCallbackActive = false;
            if (!isStreaming || streamingViews == null) return;

            boolean didUpdate = false;

            // Smoothly reveal reasoning text
            int rTarget = rawReasoningBuffer.length();
            if (displayedReasoningLen < rTarget) {
                int step = computeRevealStep(rTarget - displayedReasoningLen);
                displayedReasoningLen = Math.min(rTarget, displayedReasoningLen + step);
                if (streamingViews.reasoningText != null) {
                    streamingViews.reasoningCard.setVisibility(View.VISIBLE);
                    streamingViews.reasoningText.setText(rawReasoningBuffer.subSequence(0, displayedReasoningLen));
                }
                didUpdate = true;
            }

            // Smoothly reveal content text (liquid-ink pacing!)
            int cTarget = rawContentBuffer.length();
            if (displayedContentLen < cTarget) {
                if (streamingViews.typingRow.getVisibility() == View.VISIBLE) {
                    stopTypingAnimation();
                    streamingViews.typingRow.setVisibility(View.GONE);
                }
                if (rawReasoningBuffer.length() > 0 && !reasoningCollapsedOnContent) {
                    reasoningCollapsedOnContent = true;
                    stopThinkingTimer();
                    long elapsed = liveReasoningStartMs > 0
                            ? Math.max(0L, System.currentTimeMillis() - liveReasoningStartMs) : 0L;
                    updateReasoningHeaderLabel(streamingViews, false, elapsed);
                    setReasoningExpanded(streamingViews, false, true);
                }
                int step = computeRevealStep(cTarget - displayedContentLen);
                displayedContentLen = Math.min(cTarget, displayedContentLen + step);
                String visible = rawContentBuffer.substring(0, displayedContentLen);
                MarkdownViewBuilder.renderInto(ChatActivity.this, streamingViews.contentBox, visible, false);
                didUpdate = true;
            }

            if (didUpdate && !userScrolledUp) {
                scrollToBottomInstant();
            }

            if (displayedContentLen < rawContentBuffer.length() || displayedReasoningLen < rawReasoningBuffer.length()) {
                scheduleNextFrame();
            } else if (streamFinishedPending) {
                finalizeStreamUI();
            }
        }
    };

    /**
     * Paces SSE burst chunks into silky 60fps frames: gentle trickle when buffer is small,
     * faster catch-up when a provider sends large bursts so it never falls behind.
     */
    private static int computeRevealStep(int backlog) {
        if (backlog <= 3) return backlog;
        if (backlog <= 14) return 2;
        if (backlog <= 40) return Math.max(3, backlog / 7);
        if (backlog <= 120) return Math.max(6, backlog / 6);
        return Math.max(16, backlog / 4);
    }

    private void scheduleNextFrame() {
        if (!frameCallbackActive) {
            frameCallbackActive = true;
            choreographer.postFrameCallback(streamFrameCallback);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_chat);

            rootLayout = findViewById(R.id.root_container);
            applyWindowInsets(rootLayout);
            configureSystemBars(rootLayout);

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
            updateThinkChip();
            updateComposerButton();
            updateKeyIndicators();

            if (currentConvId != null && db.getConversation(currentConvId) != null) {
                loadConversation(currentConvId, false);
            } else {
                showWelcomeState();
            }
            refreshDrawerHistory("");
            // Silently refresh OpenRouter model catalog in the background on launch if stale.
            maybeRefreshModelsSilently(MODEL_STALE_ON_LAUNCH_MS, null);
        } catch (Throwable t) {
            showFatalStartupError(t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (keyStore == null || db == null) return;
        // Reset cleanly if user cleared all history while in Settings.
        if (currentConvId != null && db.getConversation(currentConvId) == null) {
            currentConvId = null;
            currentMessages.clear();
            showWelcomeState();
        }
        if (currentConvId == null) {
            currentModelId = keyStore.getDefaultModel();
        }
        updateModelChip();
        updateThinkChip();
        updateKeyIndicators();
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (currentMessages.isEmpty()) {
            showWelcomeState();
        }
        VoiceCallService.setListener(this);
        syncVoiceUiState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Detach UI callbacks when hidden; VoiceCallService keeps running in background!
        setVoiceVisualsAnimating(false);
        VoiceCallService.setListener(null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        syncVoiceUiState();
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
        stopThinkingTimer();
        setVoiceVisualsAnimating(false);
        VoiceCallService.setListener(null);
        if (frameCallbackActive) {
            choreographer.removeFrameCallback(streamFrameCallback);
            frameCallbackActive = false;
        }
        if (isFinishing() && activeStream != null) {
            activeStream.cancel();
            activeStream = null;
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (voiceFocusOverlay != null && voiceFocusOverlay.getVisibility() == View.VISIBLE) {
            hideVoiceFocusOverlay();
            return;
        }
        if (rootLayout != null && rootLayout.isDrawerOpen()) {
            rootLayout.close();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_VOICE_PERMS) {
            boolean micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            if (micGranted) {
                launchVoiceCallService();
            } else {
                Toast.makeText(this, "Microphone permission is needed for Voice Chat Mode", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void bindViews() {
        modelChipText = findViewById(R.id.tv_model_chip);
        chatScroll = findViewById(R.id.chat_scroll);
        welcomeContainer = findViewById(R.id.welcome_container);
        welcomeGreeting = findViewById(R.id.tv_welcome_greeting);
        noKeyCard = findViewById(R.id.no_key_card);
        starterChipsContainer = findViewById(R.id.starter_chips_container);
        messagesContainer = findViewById(R.id.messages_container);
        composerOuter = findViewById(R.id.composer_outer);
        inputComposer = findViewById(R.id.et_composer);
        btnVoiceMode = findViewById(R.id.btn_voice_mode);
        btnSend = findViewById(R.id.btn_send);
        btnThinkToggle = findViewById(R.id.btn_think_toggle);
        ivThinkIcon = findViewById(R.id.iv_think_icon);
        tvThinkLabel = findViewById(R.id.tv_think_label);
        offlineKeyHint = findViewById(R.id.tv_no_key_hint);
        btnScrollBottom = findViewById(R.id.btn_scroll_bottom);

        voiceDock = findViewById(R.id.voice_dock);
        tvVoiceNotice = findViewById(R.id.tv_voice_notice);
        voiceOrb = findViewById(R.id.voice_orb);
        voiceWaveform = findViewById(R.id.voice_waveform);
        tvVoiceStatus = findViewById(R.id.tv_voice_status);
        tvVoiceChatLabel = findViewById(R.id.tv_voice_chat_label);
        tvVoicePartial = findViewById(R.id.tv_voice_partial);
        btnVoiceMute = findViewById(R.id.btn_voice_mute);
        ivVoiceMute = findViewById(R.id.iv_voice_mute);
        tvVoiceMuteLabel = findViewById(R.id.tv_voice_mute_label);
        btnVoiceSend = findViewById(R.id.btn_voice_send);
        btnVoiceInterrupt = findViewById(R.id.btn_voice_interrupt);

        voiceFocusOverlay = findViewById(R.id.voice_focus_overlay);
        focusVoiceOrb = findViewById(R.id.focus_voice_orb);
        focusVoiceWaveform = findViewById(R.id.focus_voice_waveform);
        tvFocusStatus = findViewById(R.id.tv_focus_status);
        tvFocusChatLabel = findViewById(R.id.tv_focus_chat_label);
        tvFocusPartial = findViewById(R.id.tv_focus_partial);
        tvFocusNotice = findViewById(R.id.tv_focus_notice);
        btnFocusMute = findViewById(R.id.btn_focus_mute);
        tvFocusMuteLabel = findViewById(R.id.tv_focus_mute_label);
        btnFocusAction = findViewById(R.id.btn_focus_action);
        tvFocusActionLabel = findViewById(R.id.tv_focus_action_label);

        View overlay = findViewById(R.id.drawer_overlay);
        View scrim = findViewById(R.id.drawer_scrim);
        View panel = findViewById(R.id.drawer_panel);
        drawerSearch = findViewById(R.id.et_drawer_search);
        drawerHistoryList = findViewById(R.id.drawer_history_list);
        drawerKeyDot = findViewById(R.id.drawer_key_dot);
        drawerKeyStatus = findViewById(R.id.tv_drawer_key_status);

        rootLayout.bindViews(overlay, scrim, panel, new SwipeDrawerLayout.DrawerListener() {
            @Override
            public void onDrawerWillOpen() {
                hideKeyboard();
                refreshDrawerHistory(drawerSearch.getText().toString());
            }
            @Override public void onDrawerOpened() {}
            @Override public void onDrawerClosed() {}
        });
    }

    private void wireEvents() {
        findViewById(R.id.btn_menu).setOnClickListener(v -> {
            haptic(v);
            rootLayout.toggle();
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

        btnThinkToggle.setOnClickListener(v -> {
            haptic(v);
            showReasoningEffortDialog();
        });

        btnVoiceMode.setOnClickListener(v -> {
            haptic(v);
            onVoiceModeClicked();
        });

        findViewById(R.id.btn_voice_expand).setOnClickListener(v -> {
            haptic(v);
            showVoiceFocusOverlay();
        });

        findViewById(R.id.btn_focus_collapse).setOnClickListener(v -> {
            haptic(v);
            hideVoiceFocusOverlay();
        });

        findViewById(R.id.btn_focus_new_chat).setOnClickListener(v -> {
            haptic(v);
            startNewChat();
            Toast.makeText(this, "Started new voice chat", Toast.LENGTH_SHORT).show();
        });

        btnVoiceMute.setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_TOGGLE_MUTE);
        });

        btnFocusMute.setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_TOGGLE_MUTE);
        });

        btnVoiceSend.setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_COMMIT_UTTERANCE);
        });

        btnVoiceInterrupt.setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_INTERRUPT);
        });

        btnFocusAction.setOnClickListener(v -> {
            haptic(v);
            boolean busy = lastVoiceState == VoiceCallService.State.TRANSCRIBING
                    || lastVoiceState == VoiceCallService.State.THINKING
                    || lastVoiceState == VoiceCallService.State.SPEAKING;
            sendVoiceServiceAction(busy
                    ? VoiceCallService.ACTION_INTERRUPT
                    : VoiceCallService.ACTION_COMMIT_UTTERANCE);
        });

        findViewById(R.id.btn_voice_end).setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_STOP);
        });

        findViewById(R.id.btn_focus_end).setOnClickListener(v -> {
            haptic(v);
            sendVoiceServiceAction(VoiceCallService.ACTION_STOP);
        });

        btnSend.setOnClickListener(v -> {
            haptic(v);
            if (isStreaming) {
                stopStreaming();
            } else {
                sendCurrentPrompt();
            }
        });

        btnScrollBottom.setOnClickListener(v -> {
            haptic(v);
            userScrolledUp = false;
            scrollToBottomSmooth();
            btnScrollBottom.setVisibility(View.GONE);
        });

        // Track user scroll position precisely so auto-scroll never fights their thumb.
        chatScroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            int max = getMaxScroll();
            int distFromBottom = max - scrollY;
            if (distFromBottom > dp(72)) {
                userScrolledUp = true;
                if (messagesContainer.getVisibility() == View.VISIBLE && btnScrollBottom.getVisibility() != View.VISIBLE) {
                    btnScrollBottom.setAlpha(0f);
                    btnScrollBottom.setVisibility(View.VISIBLE);
                    btnScrollBottom.animate().alpha(1f).setDuration(160).start();
                }
            } else {
                userScrolledUp = false;
                if (btnScrollBottom.getVisibility() == View.VISIBLE) {
                    btnScrollBottom.setVisibility(View.GONE);
                }
            }
            positionScrollBottomFab();
        });

        inputComposer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateComposerButton();
                composerOuter.post(ChatActivity.this::positionScrollBottomFab);
            }
        });

        findViewById(R.id.btn_drawer_new_chat).setOnClickListener(v -> {
            haptic(v);
            rootLayout.close();
            startNewChat();
        });

        findViewById(R.id.btn_drawer_settings).setOnClickListener(v -> {
            haptic(v);
            rootLayout.close();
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

    private void positionScrollBottomFab() {
        if (composerOuter == null || btnScrollBottom == null) return;
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) btnScrollBottom.getLayoutParams();
        int desired = composerOuter.getHeight() + dp(12);
        if (desired > dp(60) && lp.bottomMargin != desired) {
            lp.bottomMargin = desired;
            btnScrollBottom.setLayoutParams(lp);
        }
    }

    private void buildStarterChips() {
        starterChipsContainer.removeAllViews();
        String[][] starters = {
                {"Explain clearly", "Explain how HTTPS encryption works in simple terms"},
                {"Write code", "Write a clean Python function to debounce API calls"},
                {"Brainstorm", "Give me 5 creative weekend app ideas for Android"},
                {"Reason through", "Compare SQLite vs Room for an offline-first Android app"}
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
        btnScrollBottom.setVisibility(View.GONE);
        userScrolledUp = false;

        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        welcomeGreeting.setText(ChatHelpers.greeting(hour));

        boolean hasKey = keyStore.hasApiKey();
        noKeyCard.setVisibility(hasKey ? View.GONE : View.VISIBLE);
        starterChipsContainer.setVisibility(hasKey ? View.VISIBLE : View.GONE);
    }

    private void startNewChat() {
        if (isStreaming) stopStreaming();
        currentConvId = null;
        currentMessages.clear();
        currentModelId = keyStore.getDefaultModel();
        updateModelChip();
        inputComposer.setText("");
        showWelcomeState();
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (VoiceCallService.isRunning()) {
            sendVoiceConvUpdate(null, currentModelId);
            updateVoiceChatLabel();
        }
    }

    private void loadConversation(String convId, boolean scrollBottom) {
        loadConversation(convId, scrollBottom, true);
    }

    private void loadConversation(String convId, boolean scrollBottom, boolean syncVoiceService) {
        if (isStreaming) stopStreaming();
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
        } else {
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
            userScrolledUp = false;
            btnScrollBottom.setVisibility(View.GONE);
            if (scrollBottom) {
                chatScroll.post(this::scrollToBottomInstant);
            }
        }
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (syncVoiceService && VoiceCallService.isRunning()) {
            sendVoiceConvUpdate(conv.id, conv.modelId);
        }
        updateVoiceChatLabel();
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

        hidePreviousRegenerateButtons();
        startAssistantGeneration();
    }

    private void startAssistantGeneration() {
        final String convId = currentConvId;
        final String modelId = currentModelId;
        final String apiKey = keyStore.getApiKey();
        final String sysPrompt = keyStore.getSystemPrompt();
        final String effort = keyStore.getReasoningEffort();

        List<Models.Message> requestHistory = new ArrayList<>(currentMessages);

        final Models.Message assistantMsg = db.addMessage(
                convId, Models.Message.ROLE_ASSISTANT, "", "", 0L, modelId, Models.Message.STATUS_STREAMING);
        currentMessages.add(assistantMsg);

        AssistantViews views = addAssistantMessageView(assistantMsg, true);
        streamingMsgObj = assistantMsg;
        streamingViews = views;
        rawContentBuffer.setLength(0);
        rawReasoningBuffer.setLength(0);
        displayedContentLen = 0;
        displayedReasoningLen = 0;
        streamFinishedPending = false;
        pendingFinishStatus = null;
        pendingFinishNote = null;
        pendingReasoningMs = 0L;
        liveReasoningStartMs = 0L;
        reasoningCollapsedOnContent = false;

        views.typingRow.setVisibility(View.VISIBLE);
        views.actionsRow.setVisibility(View.GONE);
        views.statusText.setVisibility(View.GONE);
        startTypingAnimation(views.typingRow);

        userScrolledUp = false;
        btnScrollBottom.setVisibility(View.GONE);
        isStreaming = true;
        updateComposerButton();
        chatScroll.post(this::scrollToBottomSmooth);

        activeStream = OpenRouterClient.streamChat(
                apiKey, modelId, sysPrompt, effort, requestHistory,
                new OpenRouterClient.StreamListener() {
                    @Override
                    public void onReasoningDelta(final String chunk) {
                        mainHandler.post(() -> {
                            if (streamingMsgObj == null || !assistantMsg.id.equals(streamingMsgObj.id)) return;
                            if (liveReasoningStartMs == 0L) {
                                liveReasoningStartMs = System.currentTimeMillis();
                                stopTypingAnimation();
                                streamingViews.typingRow.setVisibility(View.GONE);
                                streamingViews.reasoningCard.setVisibility(View.VISIBLE);
                                // Auto-expand gently while actively thinking so user sees live reasoning.
                                setReasoningExpanded(streamingViews, true, false);
                                startThinkingTimer(streamingViews);
                            }
                            rawReasoningBuffer.append(chunk);
                            scheduleNextFrame();
                        });
                    }

                    @Override
                    public void onDelta(final String chunk) {
                        mainHandler.post(() -> {
                            if (streamingMsgObj == null || !assistantMsg.id.equals(streamingMsgObj.id)) return;
                            rawContentBuffer.append(chunk);
                            scheduleNextFrame();
                        });
                    }

                    @Override
                    public void onComplete(final String fullText, final String fullReasoning, final long reasoningMs) {
                        mainHandler.post(() -> {
                            if (streamingMsgObj == null || !assistantMsg.id.equals(streamingMsgObj.id)) return;
                            queueStreamFinish(fullText, fullReasoning, reasoningMs, Models.Message.STATUS_OK, null);
                        });
                    }

                    @Override
                    public void onStopped(final String partialText, final String partialReasoning, final long reasoningMs) {
                        mainHandler.post(() -> {
                            if (streamingMsgObj == null || !assistantMsg.id.equals(streamingMsgObj.id)) return;
                            queueStreamFinish(partialText, partialReasoning, reasoningMs, Models.Message.STATUS_STOPPED, "Stopped");
                        });
                    }

                    @Override
                    public void onError(final String message, final String partialText, final String partialReasoning, final long reasoningMs) {
                        mainHandler.post(() -> {
                            if (streamingMsgObj == null || !assistantMsg.id.equals(streamingMsgObj.id)) return;
                            boolean hasPartial = (partialText != null && !partialText.isEmpty());
                            String status = hasPartial ? Models.Message.STATUS_STOPPED : Models.Message.STATUS_ERROR;
                            String body = hasPartial ? partialText : message;
                            // Flush immediately on error/stop.
                            rawContentBuffer.setLength(0);
                            rawContentBuffer.append(body);
                            displayedContentLen = rawContentBuffer.length();
                            rawReasoningBuffer.setLength(0);
                            if (partialReasoning != null) rawReasoningBuffer.append(partialReasoning);
                            displayedReasoningLen = rawReasoningBuffer.length();
                            pendingReasoningMs = reasoningMs;
                            pendingFinishStatus = status;
                            pendingFinishNote = message;
                            finalizeStreamUI();
                        });
                    }
                }
        );
    }

    private void queueStreamFinish(String fullText, String fullReasoning, long reasoningMs, String status, String note) {
        // Ensure buffers hold exact final text.
        if (fullText != null && fullText.length() > rawContentBuffer.length()) {
            rawContentBuffer.setLength(0);
            rawContentBuffer.append(fullText);
        }
        if (fullReasoning != null && fullReasoning.length() > rawReasoningBuffer.length()) {
            rawReasoningBuffer.setLength(0);
            rawReasoningBuffer.append(fullReasoning);
        }
        pendingReasoningMs = reasoningMs;
        pendingFinishStatus = status;
        pendingFinishNote = note;
        streamFinishedPending = true;

        // If user pressed Stop or backlog is tiny, finalize cleanly without hanging.
        if (Models.Message.STATUS_STOPPED.equals(status)
                || (rawContentBuffer.length() - displayedContentLen <= 8
                && rawReasoningBuffer.length() - displayedReasoningLen <= 8)) {
            finalizeStreamUI();
        } else {
            scheduleNextFrame();
        }
    }

    private void finalizeStreamUI() {
        if (streamingMsgObj == null || streamingViews == null) return;
        stopTypingAnimation();
        stopThinkingTimer();
        if (frameCallbackActive) {
            choreographer.removeFrameCallback(streamFrameCallback);
            frameCallbackActive = false;
        }

        final Models.Message msg = streamingMsgObj;
        final AssistantViews views = streamingViews;
        final String finalContent = rawContentBuffer.toString();
        final String finalReasoning = rawReasoningBuffer.toString();
        final String status = pendingFinishStatus != null ? pendingFinishStatus : Models.Message.STATUS_OK;
        final String note = pendingFinishNote;
        final long rMs = pendingReasoningMs;

        msg.content = finalContent;
        msg.reasoning = finalReasoning;
        msg.reasoningMs = rMs;
        msg.status = status;
        db.updateMessage(msg.id, finalContent, finalReasoning, rMs, status);

        views.typingRow.setVisibility(View.GONE);

        // Finalize reasoning card (collapsed cleanly as "Thought for Xs")
        if (!finalReasoning.trim().isEmpty()) {
            views.reasoningCard.setVisibility(View.VISIBLE);
            views.reasoningText.setText(finalReasoning);
            updateReasoningHeaderLabel(views, false, rMs);
            setReasoningExpanded(views, false, true);
        } else {
            views.reasoningCard.setVisibility(View.GONE);
        }

        // Finalize content box (selectable + clickable links)
        if (Models.Message.STATUS_ERROR.equals(status)) {
            renderErrorCard(views.contentBox, finalContent, true);
        } else {
            MarkdownViewBuilder.renderInto(this, views.contentBox, finalContent, true);
        }

        if (note != null && !note.isEmpty() && !Models.Message.STATUS_ERROR.equals(status)) {
            views.statusText.setText(note);
            views.statusText.setTextColor(getColor(
                    "Stopped".equals(note) ? R.color.text_muted : R.color.status_error));
            views.statusText.setVisibility(View.VISIBLE);
        } else {
            views.statusText.setVisibility(View.GONE);
        }

        views.actionsRow.setVisibility(View.VISIBLE);

        isStreaming = false;
        activeStream = null;
        streamingMsgObj = null;
        streamingViews = null;
        rawContentBuffer.setLength(0);
        rawReasoningBuffer.setLength(0);
        displayedContentLen = 0;
        displayedReasoningLen = 0;
        streamFinishedPending = false;
        pendingFinishStatus = null;
        pendingFinishNote = null;
        pendingReasoningMs = 0L;

        updateComposerButton();
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (!userScrolledUp) {
            chatScroll.post(this::scrollToBottomInstant);
        }
    }

    private void renderErrorCard(LinearLayout contentBox, String message, boolean showRetry) {
        contentBox.removeAllViews();
        contentBox.setTag(null);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_error_card);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView errTv = new TextView(this);
        errTv.setText(message);
        errTv.setTextColor(getColor(R.color.status_error));
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        errTv.setLineSpacing(0f, 1.38f);
        errTv.setTextIsSelectable(true);
        card.addView(errTv);

        if (showRetry) {
            TextView retry = new TextView(this);
            retry.setText("Retry");
            retry.setTextColor(getColor(R.color.text_primary));
            retry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            retry.setTypeface(null, Typeface.BOLD);
            retry.setBackgroundResource(R.drawable.bg_btn_secondary);
            retry.setPadding(dp(14), dp(6), dp(14), dp(6));
            retry.setOnClickListener(v -> {
                haptic(v);
                regenerateLastResponse();
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(10);
            card.addView(retry, rlp);
        }
        contentBox.addView(card);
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
            haptic(v);
            String[] opts = {"Copy message", "Edit & put in composer"};
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setItems(opts, (d, which) -> {
                        if (which == 0) {
                            copyText(msg.content, "Message copied");
                        } else {
                            inputComposer.setText(msg.content);
                            inputComposer.setSelection(msg.content.length());
                            inputComposer.requestFocus();
                            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                            if (imm != null) imm.showSoftInput(inputComposer, InputMethodManager.SHOW_IMPLICIT);
                        }
                    })
                    .show();
            return true;
        });

        row.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        messagesContainer.addView(row, rowLp);
    }

    private static final class AssistantViews {
        final LinearLayout reasoningCard;
        final TextView reasoningLabel;
        final ImageView reasoningChevron;
        final TextView reasoningText;
        final boolean[] reasoningExpanded = {false};
        final LinearLayout contentBox;
        final View typingRow;
        final View actionsRow;
        final TextView statusText;

        AssistantViews(LinearLayout reasoningCard, TextView reasoningLabel, ImageView reasoningChevron,
                       TextView reasoningText, LinearLayout contentBox, View typingRow,
                       View actionsRow, TextView statusText) {
            this.reasoningCard = reasoningCard;
            this.reasoningLabel = reasoningLabel;
            this.reasoningChevron = reasoningChevron;
            this.reasoningText = reasoningText;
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

        // Header: terracotta spark + short model name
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

        // Collapsible Reasoning Card (Claude-style "Thought for Xs")
        LinearLayout reasoningCard = new LinearLayout(this);
        reasoningCard.setOrientation(LinearLayout.VERTICAL);
        reasoningCard.setBackgroundResource(R.drawable.bg_thinking_card);
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rcLp.topMargin = dp(8);

        LinearLayout rHeader = new LinearLayout(this);
        rHeader.setOrientation(LinearLayout.HORIZONTAL);
        rHeader.setGravity(Gravity.CENTER_VERTICAL);
        rHeader.setBackgroundResource(R.drawable.bg_icon_btn);
        rHeader.setPadding(dp(12), dp(9), dp(10), dp(9));

        ImageView rIcon = new ImageView(this);
        rIcon.setImageResource(R.drawable.ic_think);
        rHeader.addView(rIcon, new LinearLayout.LayoutParams(dp(15), dp(15)));

        TextView rLabel = new TextView(this);
        rLabel.setText("Thought process");
        rLabel.setTextColor(getColor(R.color.text_secondary));
        rLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        rLabel.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams rlLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlLp.leftMargin = dp(7);
        rHeader.addView(rLabel, rlLp);

        ImageView rChevron = new ImageView(this);
        rChevron.setImageResource(R.drawable.ic_chevron_right);
        rHeader.addView(rChevron, new LinearLayout.LayoutParams(dp(16), dp(16)));
        reasoningCard.addView(rHeader);

        TextView rText = new TextView(this);
        rText.setTextColor(getColor(R.color.text_secondary));
        rText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        rText.setLineSpacing(0f, 1.42f);
        rText.setPadding(dp(12), dp(0), dp(12), dp(11));
        rText.setTextIsSelectable(true);
        rText.setVisibility(View.GONE);
        reasoningCard.addView(rText);

        // Typing dots placeholder
        LinearLayout typingRow = buildTypingIndicator();
        LinearLayout.LayoutParams typingLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        typingLp.topMargin = dp(10);
        typingRow.setVisibility(View.GONE);

        // Content container (incremental streaming!)
        LinearLayout contentBox = new LinearLayout(this);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        contentLp.topMargin = dp(8);

        TextView statusText = new TextView(this);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        statusText.setTextColor(getColor(R.color.text_muted));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(6);

        // Action bar
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(8);

        final AssistantViews views = new AssistantViews(
                reasoningCard, rLabel, rChevron, rText, contentBox, typingRow, actionsRow, statusText);

        rHeader.setOnClickListener(v -> {
            haptic(v);
            setReasoningExpanded(views, !views.reasoningExpanded[0], true);
        });

        if (msg.hasReasoning()) {
            reasoningCard.setVisibility(View.VISIBLE);
            rText.setText(msg.reasoning);
            updateReasoningHeaderLabel(views, false, msg.reasoningMs);
            setReasoningExpanded(views, false, false);
        } else {
            reasoningCard.setVisibility(View.GONE);
        }

        wrap.addView(reasoningCard, rcLp);
        wrap.addView(typingRow, typingLp);

        if (Models.Message.STATUS_ERROR.equals(msg.status)) {
            renderErrorCard(contentBox, msg.content, showRegenerate);
        } else if (msg.content != null && !msg.content.isEmpty()) {
            MarkdownViewBuilder.renderInto(this, contentBox, msg.content, true);
        }
        wrap.addView(contentBox, contentLp);

        if (Models.Message.STATUS_STOPPED.equals(msg.status)) {
            statusText.setText("Stopped");
            statusText.setVisibility(View.VISIBLE);
        } else {
            statusText.setVisibility(View.GONE);
        }
        wrap.addView(statusText, stLp);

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
        return views;
    }

    private void setReasoningExpanded(AssistantViews views, boolean expand, boolean animate) {
        views.reasoningExpanded[0] = expand;
        views.reasoningText.setVisibility(expand ? View.VISIBLE : View.GONE);
        if (animate) {
            views.reasoningChevron.animate().rotation(expand ? 90f : 0f).setDuration(180).start();
        } else {
            views.reasoningChevron.setRotation(expand ? 90f : 0f);
        }
    }

    private void updateReasoningHeaderLabel(AssistantViews views, boolean active, long elapsedMs) {
        String dur = ChatHelpers.formatDurationMs(elapsedMs);
        if (active) {
            views.reasoningLabel.setText(dur.isEmpty() ? "Thinking…" : "Thinking… " + dur);
            views.reasoningLabel.setTextColor(getColor(R.color.accent));
        } else {
            views.reasoningLabel.setText(dur.isEmpty() ? "Thought process" : "Thought for " + dur);
            views.reasoningLabel.setTextColor(getColor(R.color.text_secondary));
        }
    }

    private void startThinkingTimer(final AssistantViews views) {
        stopThinkingTimer();
        thinkingTimer = new Runnable() {
            @Override
            public void run() {
                if (!isStreaming || views != streamingViews || reasoningCollapsedOnContent) return;
                long elapsed = liveReasoningStartMs > 0
                        ? Math.max(0L, System.currentTimeMillis() - liveReasoningStartMs) : 0L;
                updateReasoningHeaderLabel(views, true, elapsed);
                mainHandler.postDelayed(this, 250);
            }
        };
        mainHandler.post(thinkingTimer);
    }

    private void stopThinkingTimer() {
        if (thinkingTimer != null) {
            mainHandler.removeCallbacks(thinkingTimer);
            thinkingTimer = null;
        }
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
                mainHandler.postDelayed(this, 260);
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

    private int getMaxScroll() {
        if (chatScroll.getChildCount() == 0) return 0;
        View content = chatScroll.getChildAt(0);
        return Math.max(0, content.getHeight() - chatScroll.getHeight());
    }

    private void scrollToBottomInstant() {
        int max = getMaxScroll();
        if (chatScroll.getScrollY() < max) {
            chatScroll.scrollTo(0, max);
        }
    }

    private void scrollToBottomSmooth() {
        chatScroll.post(() -> {
            int max = getMaxScroll();
            if (max > 0) chatScroll.smoothScrollTo(0, max);
        });
    }

    private void updateModelChip() {
        modelChipText.setText(ChatHelpers.shortModelName(currentModelId));
    }

    private void updateThinkChip() {
        String effort = keyStore.getReasoningEffort();
        boolean active = !SecureKeyStore.REASONING_OFF.equals(effort);
        btnThinkToggle.setBackgroundResource(active ? R.drawable.bg_think_chip_active : R.drawable.bg_chip);
        ivThinkIcon.setAlpha(active ? 1.0f : 0.50f);
        if (!active) {
            tvThinkLabel.setText("Think");
            tvThinkLabel.setTextColor(getColor(R.color.text_muted));
        } else if (SecureKeyStore.REASONING_LOW.equals(effort)) {
            tvThinkLabel.setText("Think · Low");
            tvThinkLabel.setTextColor(getColor(R.color.accent));
        } else if (SecureKeyStore.REASONING_MEDIUM.equals(effort)) {
            tvThinkLabel.setText("Think · Med");
            tvThinkLabel.setTextColor(getColor(R.color.accent));
        } else {
            tvThinkLabel.setText("Think · High");
            tvThinkLabel.setTextColor(getColor(R.color.accent));
        }
    }

    private void showReasoningEffortDialog() {
        final String[] keys = {
                SecureKeyStore.REASONING_OFF,
                SecureKeyStore.REASONING_LOW,
                SecureKeyStore.REASONING_MEDIUM,
                SecureKeyStore.REASONING_HIGH
        };
        final String[] labels = {
                "Off — Use model default (faster, fewer tokens)",
                "Low — Brief thinking for quick checks",
                "Medium — Balanced reasoning (recommended)",
                "High — Deep thinking for complex tasks"
        };
        String current = keyStore.getReasoningEffort();
        int checked = 0;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(current)) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Reasoning mode")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    keyStore.setReasoningEffort(keys[which]);
                    updateThinkChip();
                    dialog.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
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

    // --- History Drawer Content ---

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
                row.setPadding(dp(12), dp(10), dp(4), dp(10));

                TextView titleTv = new TextView(this);
                titleTv.setText(conv.title);
                titleTv.setTextColor(getColor(active ? R.color.text_primary : R.color.text_secondary));
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                titleTv.setMaxLines(1);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                String rel = ChatHelpers.relativeTime(conv.updatedAt, now);
                if (!rel.isEmpty()) {
                    TextView timeTv = new TextView(this);
                    timeTv.setText(rel);
                    timeTv.setTextColor(getColor(R.color.text_muted));
                    timeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                    timeTv.setPadding(dp(6), 0, dp(2), 0);
                    row.addView(timeTv);
                }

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
                    rootLayout.close();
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
                    if (which == 0) showRenameDialog(conv);
                    else confirmDeleteConversation(conv);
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
                    if (conv.id.equals(currentConvId)) startNewChat();
                    else refreshDrawerHistory(drawerSearch.getText().toString());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --- Model Picker Dialog (Stale-While-Revalidate, zero manual refresh button) ---

    private void maybeRefreshModelsSilently(long maxAgeMs, ModelRefreshListener listener) {
        if (listener != null) {
            modelRefreshListeners.add(listener);
        }
        long age = System.currentTimeMillis() - keyStore.getModelsUpdatedAt();
        boolean needsFetch = keyStore.getModelsUpdatedAt() == 0L || age >= maxAgeMs;
        if (!needsFetch) {
            if (listener != null && !modelRefreshInFlight.get()) {
                listener.onFinished();
                modelRefreshListeners.remove(listener);
            }
            return;
        }
        if (!modelRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        final String apiKey = keyStore.getApiKey();
        new Thread(() -> {
            final OpenRouterClient.ApiResult<List<Models.ModelInfo>> res = OpenRouterClient.fetchModels(apiKey);
            mainHandler.post(() -> {
                modelRefreshInFlight.set(false);
                if (res.ok && res.data != null && !res.data.isEmpty()) {
                    keyStore.saveCachedModels(res.data);
                    List<ModelRefreshListener> listenersCopy = new ArrayList<>(modelRefreshListeners);
                    for (ModelRefreshListener l : listenersCopy) {
                        l.onUpdated(res.data);
                    }
                }
                List<ModelRefreshListener> doneCopy = new ArrayList<>(modelRefreshListeners);
                modelRefreshListeners.clear();
                for (ModelRefreshListener l : doneCopy) {
                    l.onFinished();
                }
            });
        }).start();
    }

    private static String modelCatalogFingerprint(List<Models.ModelInfo> list) {
        if (list == null || list.isEmpty()) return "0";
        StringBuilder sb = new StringBuilder();
        sb.append(list.size()).append(':');
        sb.append(list.get(0).id).append(':');
        sb.append(list.get(list.size() - 1).id).append(':');
        int step = Math.max(1, list.size() / 16);
        for (int i = 0; i < list.size(); i += step) {
            Models.ModelInfo m = list.get(i);
            sb.append(m.id).append(m.isFree ? '1' : '0').append(',');
        }
        return sb.toString();
    }

    private void showModelPickerDialog() {
        final List<Models.ModelInfo> allModels = new ArrayList<>(keyStore.getCachedModels());
        final String[] currentFingerprint = {modelCatalogFingerprint(allModels)};
        final boolean[] freeOnly = {keyStore.isModelsFreeOnly()};
        final boolean[] dialogDismissed = {false};

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(6));

        final EditText search = new EditText(this);
        search.setHint("Search models or enter custom ID…");
        search.setTextColor(getColor(R.color.text_primary));
        search.setHintTextColor(getColor(R.color.text_muted));
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        search.setSingleLine(true);
        search.setBackgroundResource(R.drawable.bg_input);
        search.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(search);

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
        freeChip.setTextColor(getColor(freeOnly[0] ? R.color.status_ok : R.color.text_secondary));
        freeChip.setBackgroundResource(freeOnly[0] ? R.drawable.bg_drawer_item_active : R.drawable.bg_chip);
        freeChip.setPadding(dp(12), dp(6), dp(12), dp(6));
        bar.addView(freeChip);

        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final TextView statusLabel = new TextView(this);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        statusLabel.setTextColor(getColor(R.color.text_muted));
        statusLabel.setPadding(dp(6), dp(4), dp(4), dp(4));
        bar.addView(statusLabel);
        root.addView(bar, barLp);

        final ScrollView scroll = new ScrollView(this);
        int maxH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.46f);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH));

        final AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Choose model")
                .setView(root)
                .setNegativeButton("Close", null)
                .create();

        final Runnable updateCountLabel = () -> {
            if (modelRefreshInFlight.get()) {
                statusLabel.setText("Updating…");
            } else {
                int matchCount = 0;
                for (Models.ModelInfo m : allModels) {
                    if (freeOnly[0] && !m.isFree) continue;
                    matchCount++;
                }
                statusLabel.setText(matchCount + (freeOnly[0] ? " free" : " models"));
            }
        };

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
                if (shown >= 150) break;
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
                if (selected) {
                    ImageView chk = new ImageView(this);
                    chk.setImageResource(R.drawable.ic_check);
                    LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(dp(15), dp(15));
                    cLp.leftMargin = dp(4);
                    top.addView(chk, cLp);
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
            updateCountLabel.run();
        };

        freeChip.setOnClickListener(v -> {
            freeOnly[0] = !freeOnly[0];
            keyStore.setModelsFreeOnly(freeOnly[0]);
            freeChip.setBackgroundResource(freeOnly[0] ? R.drawable.bg_drawer_item_active : R.drawable.bg_chip);
            freeChip.setTextColor(getColor(freeOnly[0] ? R.color.status_ok : R.color.text_secondary));
            renderModels.run();
        });

        final ModelRefreshListener refreshListener = new ModelRefreshListener() {
            @Override
            public void onUpdated(final List<Models.ModelInfo> newModels) {
                if (dialogDismissed[0] || !dialog.isShowing()) return;
                String newFp = modelCatalogFingerprint(newModels);
                if (newFp.equals(currentFingerprint[0])) return;
                currentFingerprint[0] = newFp;
                final int savedScrollY = scroll.getScrollY();

                // Smooth cross-fade replacing the cached list with fresh data.
                listContainer.animate().cancel();
                listContainer.animate()
                        .alpha(0f)
                        .setDuration(90)
                        .withEndAction(() -> {
                            if (dialogDismissed[0]) return;
                            allModels.clear();
                            allModels.addAll(newModels);
                            renderModels.run();
                            scroll.post(() -> scroll.scrollTo(0, savedScrollY));
                            listContainer.animate().alpha(1f).setDuration(160).start();
                        })
                        .start();
            }

            @Override
            public void onFinished() {
                if (!dialogDismissed[0]) {
                    updateCountLabel.run();
                }
            }
        };

        dialog.setOnDismissListener(d -> {
            dialogDismissed[0] = true;
            modelRefreshListeners.remove(refreshListener);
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

        // Trigger silent stale-while-revalidate refresh without blocking the dialog.
        maybeRefreshModelsSilently(MODEL_STALE_ON_PICKER_MS, refreshListener);
        updateCountLabel.run();
    }

    private void selectModel(String modelId) {
        currentModelId = modelId;
        keyStore.setDefaultModel(modelId);
        if (currentConvId != null) {
            db.updateConversationModel(currentConvId, modelId);
        }
        updateModelChip();
        if (VoiceCallService.isRunning()) {
            sendVoiceConvUpdate(currentConvId, currentModelId);
        }
        Toast.makeText(this, "Using " + ChatHelpers.shortModelName(modelId), Toast.LENGTH_SHORT).show();
    }

    // --- Integrated Voice Chat Sheet & Expandable Focus Mode ---

    private void onVoiceModeClicked() {
        if (!keyStore.hasApiKey()) {
            Toast.makeText(this, "Add your OpenRouter API key in Settings first", Toast.LENGTH_SHORT).show();
            openSettings();
            return;
        }
        if (VoiceCallService.isRunning()) {
            syncVoiceUiState();
            return;
        }
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_VOICE_PERMS);
            return;
        }
        launchVoiceCallService();
    }

    private void launchVoiceCallService() {
        if (isStreaming) stopStreaming();
        hideKeyboard();
        Intent startIntent = new Intent(this, VoiceCallService.class)
                .setAction(VoiceCallService.ACTION_START)
                .putExtra(VoiceCallService.EXTRA_CONV_ID, currentConvId)
                .putExtra(VoiceCallService.EXTRA_MODEL_ID, currentModelId);
        startForegroundService(startIntent);
        showVoiceDock();
        tvVoiceStatus.setText("Starting…");
        tvFocusStatus.setText("Starting…");
        onPartialTranscript("");
        onNotice("", false);
        updateVoiceChatLabel();
    }

    private void sendVoiceServiceAction(String action) {
        Intent intent = new Intent(this, VoiceCallService.class).setAction(action);
        startService(intent);
    }

    private void sendVoiceConvUpdate(String convId, String modelId) {
        Intent intent = new Intent(this, VoiceCallService.class)
                .setAction(VoiceCallService.ACTION_SET_CONV)
                .putExtra(VoiceCallService.EXTRA_CONV_ID, convId)
                .putExtra(VoiceCallService.EXTRA_MODEL_ID, modelId);
        startService(intent);
    }

    private void showVoiceDock() {
        if (voiceDock == null || composerOuter == null) return;
        hideKeyboard();
        composerOuter.setVisibility(View.GONE);
        if (voiceDock.getVisibility() != View.VISIBLE) {
            voiceDock.setAlpha(0f);
            voiceDock.setTranslationY(dp(18));
            voiceDock.setVisibility(View.VISIBLE);
            voiceDock.animate().alpha(1f).translationY(0f).setDuration(220).start();
        }
        voiceDock.post(this::positionScrollBottomFab);
        setVoiceVisualsAnimating(true);
        updateVoiceChatLabel();
    }

    private void hideVoiceDock() {
        if (voiceDock == null || composerOuter == null) return;
        hideVoiceFocusOverlay();
        setVoiceVisualsAnimating(false);
        voiceDock.setVisibility(View.GONE);
        composerOuter.setVisibility(View.VISIBLE);
        composerOuter.post(this::positionScrollBottomFab);
    }

    private void showVoiceFocusOverlay() {
        if (voiceFocusOverlay == null) return;
        hideKeyboard();
        if (rootLayout != null) {
            if (rootLayout.isDrawerOpen()) rootLayout.close();
            rootLayout.setSwipeEnabled(false);
        }
        voiceFocusOverlay.setAlpha(0f);
        voiceFocusOverlay.setVisibility(View.VISIBLE);
        voiceFocusOverlay.animate().alpha(1f).setDuration(200).start();
        setVoiceVisualsAnimating(true);
        updateVoiceChatLabel();
    }

    private void hideVoiceFocusOverlay() {
        if (voiceFocusOverlay == null || voiceFocusOverlay.getVisibility() != View.VISIBLE) return;
        voiceFocusOverlay.setVisibility(View.GONE);
        if (rootLayout != null) rootLayout.setSwipeEnabled(true);
    }

    private void setVoiceVisualsAnimating(boolean active) {
        if (voiceOrb != null) voiceOrb.setAnimating(active && voiceDock != null && voiceDock.getVisibility() == View.VISIBLE);
        if (voiceWaveform != null) voiceWaveform.setAnimating(active && voiceDock != null && voiceDock.getVisibility() == View.VISIBLE);
        if (focusVoiceOrb != null) focusVoiceOrb.setAnimating(active && voiceFocusOverlay != null && voiceFocusOverlay.getVisibility() == View.VISIBLE);
        if (focusVoiceWaveform != null) focusVoiceWaveform.setAnimating(active && voiceFocusOverlay != null && voiceFocusOverlay.getVisibility() == View.VISIBLE);
    }

    private void updateVoiceChatLabel() {
        String dockText;
        String focusText;
        if (currentConvId == null) {
            dockText = "New voice chat · Live in background";
            focusText = "New voice chat";
        } else {
            Models.Conversation conv = db.getConversation(currentConvId);
            String title = (conv != null && conv.title != null && !conv.title.isEmpty())
                    ? conv.title : "Current chat";
            dockText = "Continuing: " + title;
            focusText = "Continuing: " + title;
        }
        if (tvVoiceChatLabel != null) tvVoiceChatLabel.setText(dockText);
        if (tvFocusChatLabel != null) tvFocusChatLabel.setText(focusText);
    }

    private void syncVoiceUiState() {
        boolean running = VoiceCallService.isRunning();
        if (!running) {
            if (voiceDock != null && voiceDock.getVisibility() == View.VISIBLE) {
                hideVoiceDock();
            }
            return;
        }
        String serviceConv = VoiceCallService.getActiveConversationId();
        if (serviceConv != null && !serviceConv.equals(currentConvId) && db.getConversation(serviceConv) != null) {
            loadConversation(serviceConv, true, false);
        }
        showVoiceDock();
        onStateChanged(VoiceCallService.getCurrentState(), VoiceCallService.getCurrentStatusText());
        onPartialTranscript(VoiceCallService.getLastPartialTranscript());
        onNotice(VoiceCallService.getLastNoticeMessage(), VoiceCallService.isLastNoticeError());
    }

    @Override
    public void onStateChanged(VoiceCallService.State state, String statusText) {
        lastVoiceState = state;
        String label = (statusText == null || statusText.isEmpty()) ? state.name() : statusText;
        tvVoiceStatus.setText(label);
        tvFocusStatus.setText(label);

        if (voiceOrb != null) voiceOrb.setState(state);
        if (voiceWaveform != null) voiceWaveform.setState(state);
        if (focusVoiceOrb != null) focusVoiceOrb.setState(state);
        if (focusVoiceWaveform != null) focusVoiceWaveform.setState(state);

        boolean muted = VoiceCallService.isMuted() || state == VoiceCallService.State.MUTED;
        ivVoiceMute.setImageResource(muted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        btnVoiceMute.setBackgroundResource(muted ? R.drawable.bg_think_chip_active : R.drawable.bg_voice_pill_btn);
        tvVoiceMuteLabel.setText(muted ? "Unmute" : "Mute");
        tvVoiceMuteLabel.setTextColor(getColor(muted ? R.color.accent : R.color.text_primary));

        btnFocusMute.setImageResource(muted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        btnFocusMute.setBackgroundResource(muted ? R.drawable.bg_think_chip_active : R.drawable.bg_voice_pill_btn);
        tvFocusMuteLabel.setText(muted ? "Unmute" : "Mute");

        boolean busy = state == VoiceCallService.State.TRANSCRIBING
                || state == VoiceCallService.State.THINKING
                || state == VoiceCallService.State.SPEAKING;

        boolean canSend = !muted && (state == VoiceCallService.State.LISTENING || state == VoiceCallService.State.CAPTURING);
        btnVoiceSend.setAlpha(canSend ? 1.0f : 0.42f);
        btnVoiceSend.setEnabled(canSend);

        btnVoiceInterrupt.setAlpha(busy ? 1.0f : 0.42f);
        btnVoiceInterrupt.setEnabled(busy);

        if (btnFocusAction != null && tvFocusActionLabel != null) {
            btnFocusAction.setImageResource(busy ? R.drawable.ic_stop : R.drawable.ic_send);
            tvFocusActionLabel.setText(busy ? "Stop" : "Send");
            btnFocusAction.setEnabled(!muted || busy);
            btnFocusAction.setAlpha((!muted || busy) ? 1.0f : 0.42f);
        }

        updateVoiceChatLabel();
    }

    @Override
    public void onAmplitude(float level01, boolean speechDetected) {
        if (voiceOrb != null) voiceOrb.setAmplitude(level01, speechDetected);
        if (voiceWaveform != null) voiceWaveform.setAmplitude(level01, speechDetected);
        if (focusVoiceOrb != null) focusVoiceOrb.setAmplitude(level01, speechDetected);
        if (focusVoiceWaveform != null) focusVoiceWaveform.setAmplitude(level01, speechDetected);
    }

    @Override
    public void onPartialTranscript(String partialText) {
        boolean hasText = partialText != null && !partialText.trim().isEmpty();
        if (tvVoicePartial != null) {
            tvVoicePartial.setText(hasText ? "“" + partialText.trim() + "”" : "");
            tvVoicePartial.setVisibility(hasText ? View.VISIBLE : View.GONE);
        }
        if (tvFocusPartial != null) {
            tvFocusPartial.setText(hasText
                    ? "“" + partialText.trim() + "”"
                    : "Speak naturally — your chat saves automatically");
            tvFocusPartial.setTextColor(getColor(hasText ? R.color.text_primary : R.color.text_secondary));
        }
        if (voiceDock != null && voiceDock.getVisibility() == View.VISIBLE) {
            voiceDock.post(this::positionScrollBottomFab);
        }
    }

    @Override
    public void onNotice(String message, boolean isError) {
        boolean show = message != null && !message.trim().isEmpty();
        int bg = isError ? R.drawable.bg_error_card : R.drawable.bg_voice_info;
        int color = isError ? getColor(R.color.status_error) : 0xFFE8B982;

        if (tvVoiceNotice != null) {
            if (show) {
                tvVoiceNotice.setBackgroundResource(bg);
                tvVoiceNotice.setTextColor(color);
                tvVoiceNotice.setText(message.trim());
                tvVoiceNotice.setVisibility(View.VISIBLE);
            } else {
                tvVoiceNotice.setVisibility(View.GONE);
                tvVoiceNotice.setText("");
            }
        }
        if (tvFocusNotice != null) {
            if (show) {
                tvFocusNotice.setBackgroundResource(bg);
                tvFocusNotice.setTextColor(color);
                tvFocusNotice.setText(message.trim());
                tvFocusNotice.setVisibility(View.VISIBLE);
            } else {
                tvFocusNotice.setVisibility(View.GONE);
                tvFocusNotice.setText("");
            }
        }
        if (voiceDock != null) voiceDock.post(this::positionScrollBottomFab);
    }

    @Override
    public void onConversationUpdated(String conversationId, boolean isNewMessage) {
        if (conversationId == null || conversationId.isEmpty()) return;
        refreshDrawerHistory(drawerSearch.getText().toString());
        if (!isStreaming) {
            if (currentConvId == null || currentConvId.equals(conversationId)) {
                currentConvId = conversationId;
                loadConversation(conversationId, isNewMessage, false);
            }
        }
        updateVoiceChatLabel();
    }

    @Override
    public void onCallEnded() {
        hideVoiceFocusOverlay();
        if (voiceDock != null && voiceDock.getVisibility() == View.VISIBLE) {
            hideVoiceDock();
        }
        refreshDrawerHistory(drawerSearch.getText().toString());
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
                    window.setDecorFitsSystemWindows(false);
                }
                WindowInsetsController controller = root.getWindowInsetsController();
                if (controller == null) controller = window.getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private void applyWindowInsets(final View root) {
        if (root == null) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (insets == null) return null;
            try {
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                if (sys != null) {
                    v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
                }
                int imeBottom = (ime != null) ? ime.bottom : 0;

                // Gently keep the latest message visible when the keyboard opens.
                if (imeBottom > lastKeyboardInset && imeBottom > 0 && !userScrolledUp && chatScroll != null) {
                    chatScroll.post(this::scrollToBottomInstant);
                }
                lastKeyboardInset = imeBottom;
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
