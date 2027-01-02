package com.raghudinesht.openchat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Background Foreground Service powering OpenChat's world-class Voice Chat Mode.
 *
 * Dual-engine architecture so voice works reliably out-of-the-box with zero 402 stalls:
 *   - STT default: Android SpeechRecognizer (instant live word-by-word captions, $0, zero 402!)
 *     Optional: OpenRouter Free STT (fish-audio/transcribe-2-pro:free) with automatic session
 *     fallback to Android SpeechRecognizer on HTTP 402 / API errors.
 *   - LLM: Active chat model (default openrouter/free) streaming SSE directly into ChatDatabase.
 *   - TTS default: OpenRouter Free (fish-audio/s3-pro:free -> s2.1-pro-free:free) with automatic
 *     latched session fallback to Android TextToSpeech on HTTP 402 / error (zero repeated spam),
 *     OR pure on-device Android TextToSpeech.
 */
public class VoiceCallService extends Service {

    public enum State {
        IDLE,
        LISTENING,
        CAPTURING,
        TRANSCRIBING,
        THINKING,
        SPEAKING,
        MUTED,
        ERROR
    }

    public interface Listener {
        void onStateChanged(State state, String statusText);
        void onAmplitude(float level01, boolean speechDetected);
        void onPartialTranscript(String partialText);
        void onNotice(String message, boolean isError);
        void onConversationUpdated(String conversationId, boolean isNewMessage);
        void onCallEnded();
    }

    public static final String ACTION_START = "com.raghudinesht.openchat.voice.START";
    public static final String ACTION_STOP = "com.raghudinesht.openchat.voice.STOP";
    public static final String ACTION_TOGGLE_MUTE = "com.raghudinesht.openchat.voice.TOGGLE_MUTE";
    public static final String ACTION_INTERRUPT = "com.raghudinesht.openchat.voice.INTERRUPT";
    public static final String ACTION_COMMIT_UTTERANCE = "com.raghudinesht.openchat.voice.COMMIT";
    public static final String ACTION_SET_CONV = "com.raghudinesht.openchat.voice.SET_CONV";
    public static final String ACTION_RELOAD_ENGINES = "com.raghudinesht.openchat.voice.RELOAD_ENGINES";
    public static final String EXTRA_CONV_ID = "extra_conv_id";
    public static final String EXTRA_MODEL_ID = "extra_model_id";

    private static final String CHANNEL_ID = "openchat_voice_call";
    private static final int NOTIF_ID = 4102;

    private static final int SAMPLE_RATE = 16_000;
    private static final int CHUNK_SAMPLES = 1_600;   // 100 ms per frame
    private static final int PRE_ROLL_FRAMES = 5;     // 500 ms pre-roll
    private static final int SILENCE_END_FRAMES = 11; // ~1.1 s silence ends utterance
    private static final int MIN_SPEECH_FRAMES = 2;
    private static final int MAX_SPEECH_FRAMES = 450;

    private static final String VOICE_SYSTEM_ADDENDUM =
            "You are in a live voice conversation with the user while they work on other tasks (such as reading papers). "
                    + "Respond naturally in concise, clear, plain spoken English—typically 2 to 5 sentences unless asked for detail. "
                    + "Avoid markdown formatting, code fences, bullet symbols, tables, and raw URLs.";

    private static final String POISON_SENTENCE = "\u0000__END__\u0000";

    // Shared live state for UI sync
    private static volatile Listener activeListener;
    private static volatile boolean running = false;
    private static volatile State currentState = State.IDLE;
    private static volatile String currentStatusText = "Idle";
    private static volatile String lastPartialTranscript = "";
    private static volatile String lastNoticeMessage = "";
    private static volatile boolean lastNoticeIsError = false;
    private static volatile String activeConvId = null;
    private static volatile boolean muted = false;

    public static boolean isRunning() { return running; }
    public static State getCurrentState() { return currentState; }
    public static String getCurrentStatusText() { return currentStatusText; }
    public static String getLastPartialTranscript() { return lastPartialTranscript; }
    public static String getLastNoticeMessage() { return lastNoticeMessage; }
    public static boolean isLastNoticeError() { return lastNoticeIsError; }
    public static String getActiveConversationId() { return activeConvId; }
    public static boolean isMuted() { return muted; }

    public static void setListener(Listener listener) {
        activeListener = listener;
        if (listener != null && running) {
            listener.onStateChanged(currentState, currentStatusText);
            listener.onPartialTranscript(lastPartialTranscript);
            listener.onNotice(lastNoticeMessage, lastNoticeIsError);
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean callActive = new AtomicBoolean(false);
    private final AtomicBoolean interruptFlag = new AtomicBoolean(false);
    private final AtomicBoolean forceCommitFlag = new AtomicBoolean(false);
    private final AtomicInteger turnToken = new AtomicInteger(0);

    // Session latches so HTTP 402 never spams repeated errors every turn/sentence
    private volatile boolean cloudSttDisabledForSession = false;
    private volatile boolean cloudTtsDisabledForSession = false;

    private SecureKeyStore keyStore;
    private ChatDatabase db;
    private String activeModelId = SecureKeyStore.FALLBACK_DEFAULT_MODEL;

    // Cloud STT capture thread
    private Thread captureThread;
    private volatile AudioRecord audioRecord;

    // Device SpeechRecognizer (always touched on mainHandler thread)
    private SpeechRecognizer speechRecognizer;
    private boolean recognizerListening = false;
    private String latestPartialText = "";
    private Runnable restartRecognizerRunnable = null;

    // LLM & TTS
    private volatile OpenRouterClient.StreamHandle activeStream;
    private volatile MediaPlayer mediaPlayer;
    private volatile TextToSpeech localTts;
    private volatile boolean localTtsReady = false;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;

    @Override
    public void onCreate() {
        super.onCreate();
        keyStore = new SecureKeyStore(this);
        db = new ChatDatabase(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createNotificationChannel();
        initLocalTts();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopCall();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_MUTE.equals(action)) {
            toggleMute();
            return START_STICKY;
        }
        if (ACTION_INTERRUPT.equals(action)) {
            interruptSpeakingOrThinking();
            resumeListening();
            return START_STICKY;
        }
        if (ACTION_COMMIT_UTTERANCE.equals(action)) {
            if (isUsingDeviceStt()) {
                mainHandler.post(this::commitDeviceSpeechNow);
            } else {
                forceCommitFlag.set(true);
            }
            return START_STICKY;
        }
        if (ACTION_RELOAD_ENGINES.equals(action)) {
            cloudSttDisabledForSession = false;
            cloudTtsDisabledForSession = false;
            setNotice("", false);
            if (running && !muted && currentState != State.THINKING && currentState != State.SPEAKING) {
                stopAllCapture();
                startActiveSttEngine();
            }
            return START_STICKY;
        }
        if (ACTION_SET_CONV.equals(action)) {
            interruptSpeakingOrThinking();
            String convId = intent.getStringExtra(EXTRA_CONV_ID);
            String modelId = intent.getStringExtra(EXTRA_MODEL_ID);
            activeConvId = (convId != null && !convId.trim().isEmpty()) ? convId.trim() : null;
            if (modelId != null && !modelId.trim().isEmpty()) {
                activeModelId = modelId.trim();
            }
            setPartial("");
            setNotice("", false);
            if (running) resumeListening();
            return START_STICKY;
        }
        if (ACTION_START.equals(action)) {
            String convId = intent.getStringExtra(EXTRA_CONV_ID);
            String modelId = intent.getStringExtra(EXTRA_MODEL_ID);
            activeModelId = (modelId != null && !modelId.trim().isEmpty())
                    ? modelId.trim() : keyStore.getDefaultModel();
            activeConvId = (convId != null && !convId.trim().isEmpty())
                    ? convId.trim() : null;
            cloudSttDisabledForSession = false;
            cloudTtsDisabledForSession = false;
            setPartial("");
            setNotice("", false);
            if (!running) {
                startCall();
            } else {
                updateNotification(currentStatusText);
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopCallInternal();
        mainHandler.post(this::destroySpeechRecognizer);
        if (localTts != null) {
            try { localTts.stop(); localTts.shutdown(); } catch (Throwable ignored) {}
            localTts = null;
        }
        super.onDestroy();
    }

    private boolean isUsingDeviceStt() {
        return cloudSttDisabledForSession
                || SecureKeyStore.VOICE_ENGINE_DEVICE.equals(keyStore.getVoiceSttEngine());
    }

    private void startCall() {
        if (!keyStore.hasApiKey()) {
            setNotice("Add your OpenRouter API key in Settings first.", true);
            setState(State.ERROR, "Missing API key");
            stopSelf();
            return;
        }

        running = true;
        muted = false;
        callActive.set(true);
        forceCommitFlag.set(false);
        setNotice("", false);

        String initialStatus = defaultListeningLabel();
        Notification notif = buildNotification(initialStatus);
        try {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (Throwable t) {
            running = false;
            callActive.set(false);
            setNotice("Microphone service blocked: " + t.getMessage(), true);
            setState(State.ERROR, "Service blocked");
            stopSelf();
            return;
        }

        requestAudioFocus();
        setState(State.LISTENING, initialStatus);
        startActiveSttEngine();
    }

    private void startActiveSttEngine() {
        if (!callActive.get() || muted) return;
        if (isUsingDeviceStt()) {
            releaseAudioRecord();
            mainHandler.post(this::startDeviceSpeechListening);
        } else {
            mainHandler.post(this::destroySpeechRecognizer);
            startCloudCaptureLoop();
        }
    }

    private void stopAllCapture() {
        mainHandler.post(this::cancelDeviceSpeechListening);
        releaseAudioRecord();
    }

    private void stopCall() {
        stopCallInternal();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void stopCallInternal() {
        callActive.set(false);
        turnToken.incrementAndGet();
        forceCommitFlag.set(false);
        interruptSpeakingOrThinking();
        running = false;
        muted = false;
        releaseAudioRecord();
        mainHandler.post(this::destroySpeechRecognizer);
        abandonAudioFocus();
        setPartial("");
        currentState = State.IDLE;
        currentStatusText = "Idle";
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onCallEnded();
        });
    }

    private void toggleMute() {
        muted = !muted;
        if (muted) {
            forceCommitFlag.set(false);
            setPartial("");
            interruptSpeakingOrThinking();
            mainHandler.post(this::cancelDeviceSpeechListening);
            setState(State.MUTED, "Muted");
        } else {
            resumeListening();
        }
    }

    private void interruptSpeakingOrThinking() {
        interruptFlag.set(true);
        turnToken.incrementAndGet();
        OpenRouterClient.StreamHandle stream = activeStream;
        if (stream != null) {
            stream.cancel();
            activeStream = null;
        }
        MediaPlayer mp = mediaPlayer;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
            mediaPlayer = null;
        }
        if (localTts != null) {
            try { localTts.stop(); } catch (Throwable ignored) {}
        }
        emitAmplitude(0f, false);
    }

    // --- Engine 1: Android On-Device / System SpeechRecognizer (instant live captions, $0, zero 402!) ---

    private void ensureSpeechRecognizer() {
        if (speechRecognizer != null) return;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setNotice("No speech recognition service found on this device. Switching to OpenRouter STT.", false);
            return;
        }
        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    if (!callActive.get() || muted || currentState == State.THINKING || currentState == State.SPEAKING) return;
                    recognizerListening = true;
                    setState(State.LISTENING, defaultListeningLabel());
                }

                @Override
                public void onBeginningOfSpeech() {
                    if (!callActive.get() || muted) return;
                    setState(State.CAPTURING, "Hearing you…");
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                    if (!callActive.get() || muted) return;
                    if (currentState != State.LISTENING && currentState != State.CAPTURING) return;
                    // Android rmsdB typically spans -2 dB (silence) to +10 dB (loud speech).
                    float normalized = Math.max(0f, Math.min(1f, (rmsdB + 2f) / 11f));
                    emitAmplitude(normalized, normalized > 0.30f || currentState == State.CAPTURING);
                }

                @Override public void onBufferReceived(byte[] buffer) {}

                @Override
                public void onEndOfSpeech() {
                    if (!callActive.get() || muted) return;
                    emitAmplitude(0f, false);
                }

                @Override
                public void onError(int error) {
                    recognizerListening = false;
                    emitAmplitude(0f, false);
                    if (!callActive.get() || muted || currentState == State.THINKING || currentState == State.SPEAKING) {
                        return;
                    }
                    // If user spoke partial words before timeout, submit them rather than dropping!
                    if (!latestPartialText.trim().isEmpty()
                            && (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)) {
                        String text = latestPartialText.trim();
                        latestPartialText = "";
                        setPartial("");
                        dispatchTranscribedTextAsync(text);
                        return;
                    }
                    latestPartialText = "";
                    setPartial("");

                    if (error == SpeechRecognizer.ERROR_NO_MATCH
                            || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                            || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        scheduleRecognizerRestart(error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ? 700L : 260L);
                    } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        setNotice("Microphone permission required for voice input.", true);
                        setState(State.ERROR, "Mic permission needed");
                    } else if (error == SpeechRecognizer.ERROR_AUDIO) {
                        setNotice("Audio capture error — restarting mic…", false);
                        scheduleRecognizerRestart(900L);
                    } else {
                        scheduleRecognizerRestart(600L);
                    }
                }

                @Override
                public void onResults(Bundle results) {
                    recognizerListening = false;
                    emitAmplitude(0f, false);
                    if (!callActive.get() || muted) return;
                    ArrayList<String> matches = results != null
                            ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    String text = (matches != null && !matches.isEmpty()) ? matches.get(0) : latestPartialText;
                    latestPartialText = "";
                    setPartial("");
                    if (text != null && !text.trim().isEmpty()) {
                        dispatchTranscribedTextAsync(text.trim());
                    } else {
                        scheduleRecognizerRestart(220L);
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (!callActive.get() || muted) return;
                    ArrayList<String> partial = partialResults != null
                            ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    if (partial != null && !partial.isEmpty() && partial.get(0) != null) {
                        String p = partial.get(0).trim();
                        if (!p.isEmpty()) {
                            latestPartialText = p;
                            setPartial(p);
                            if (currentState == State.LISTENING) {
                                setState(State.CAPTURING, "Hearing you…");
                            }
                        }
                    }
                }

                @Override public void onEvent(int eventType, Bundle params) {}
            });
        } catch (Throwable t) {
            speechRecognizer = null;
            setNotice("Device speech recognizer unavailable: " + t.getMessage(), true);
        }
    }

    private void startDeviceSpeechListening() {
        cancelRestartRunnable();
        if (!callActive.get() || muted || !isUsingDeviceStt()) return;
        if (currentState == State.THINKING || currentState == State.SPEAKING || currentState == State.TRANSCRIBING) return;

        ensureSpeechRecognizer();
        if (speechRecognizer == null) {
            // Fall back to AudioRecord + OpenRouter STT if phone lacks SpeechRecognizer
            if (!cloudSttDisabledForSession) {
                startCloudCaptureLoop();
            }
            return;
        }

        try {
            if (recognizerListening) {
                speechRecognizer.cancel();
                recognizerListening = false;
            }
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag());
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 950L);
            latestPartialText = "";
            speechRecognizer.startListening(intent);
            recognizerListening = true;
        } catch (Throwable t) {
            recognizerListening = false;
            scheduleRecognizerRestart(800L);
        }
    }

    private void commitDeviceSpeechNow() {
        if (speechRecognizer == null) return;
        if (!latestPartialText.trim().isEmpty()) {
            String text = latestPartialText.trim();
            latestPartialText = "";
            setPartial("");
            cancelDeviceSpeechListening();
            dispatchTranscribedTextAsync(text);
        } else {
            try { speechRecognizer.stopListening(); } catch (Throwable ignored) {}
        }
    }

    private void cancelDeviceSpeechListening() {
        cancelRestartRunnable();
        recognizerListening = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.cancel(); } catch (Throwable ignored) {}
        }
    }

    private void destroySpeechRecognizer() {
        cancelRestartRunnable();
        recognizerListening = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.cancel(); } catch (Throwable ignored) {}
            try { speechRecognizer.destroy(); } catch (Throwable ignored) {}
            speechRecognizer = null;
        }
    }

    private void scheduleRecognizerRestart(long delayMs) {
        cancelRestartRunnable();
        if (!callActive.get() || muted || !isUsingDeviceStt()) return;
        restartRecognizerRunnable = () -> {
            if (callActive.get() && !muted && isUsingDeviceStt()
                    && currentState != State.THINKING && currentState != State.SPEAKING
                    && currentState != State.TRANSCRIBING) {
                startDeviceSpeechListening();
            }
        };
        mainHandler.postDelayed(restartRecognizerRunnable, delayMs);
    }

    private void cancelRestartRunnable() {
        if (restartRecognizerRunnable != null) {
            mainHandler.removeCallbacks(restartRecognizerRunnable);
            restartRecognizerRunnable = null;
        }
    }

    // --- Engine 2: AudioRecord + OpenRouter Free STT (auto-falls back to device on 402/error!) ---

    private AudioRecord openAudioRecordWithFallback(int audioSource, int bufBytes) {
        try {
            AudioRecord rec = new AudioRecord(
                    audioSource, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording();
                if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    return rec;
                }
            }
            rec.release();
        } catch (Throwable ignored) {}
        return null;
    }

    private void startCloudCaptureLoop() {
        if (captureThread != null && captureThread.isAlive()) return;
        captureThread = new Thread(() -> {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, CHUNK_SAMPLES * 6);

            AudioRecord rec = openAudioRecordWithFallback(MediaRecorder.AudioSource.MIC, bufBytes);
            boolean usingMic = (rec != null);
            if (rec == null) {
                rec = openAudioRecordWithFallback(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes);
            }
            if (rec == null) {
                switchToDeviceSttWithNotice("Could not open mic — switched to device speech.");
                return;
            }
            audioRecord = rec;

            short[] frame = new short[CHUNK_SAMPLES];
            short[][] preRoll = new short[PRE_ROLL_FRAMES][];
            int preRollIdx = 0;
            short[] utterance = new short[SAMPLE_RATE * 46];
            int utteranceLen = 0;

            double noiseFloor = 90.0;
            boolean inSpeech = false;
            int speechFrames = 0;
            int silenceFrames = 0;
            int zeroStreak = 0;

            while (callActive.get() && !isUsingDeviceStt()) {
                if (muted || currentState == State.TRANSCRIBING
                        || currentState == State.THINKING
                        || currentState == State.SPEAKING) {
                    forceCommitFlag.set(false);
                    try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                    inSpeech = false;
                    speechFrames = 0;
                    silenceFrames = 0;
                    utteranceLen = 0;
                    emitAmplitude(0f, false);
                    continue;
                }

                int read = rec.read(frame, 0, CHUNK_SAMPLES);
                if (read <= 0) {
                    try { Thread.sleep(25); } catch (InterruptedException ignored) {}
                    continue;
                }

                double rms = WavEncoder.computeRms(frame, read);
                if (rms < 0.5) {
                    zeroStreak++;
                    if (zeroStreak == 30 && usingMic) {
                        releaseAudioRecord();
                        AudioRecord alt = openAudioRecordWithFallback(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes);
                        if (alt != null) {
                            rec = alt;
                            audioRecord = alt;
                            usingMic = false;
                            zeroStreak = 0;
                            continue;
                        }
                    }
                } else {
                    zeroStreak = 0;
                }

                float level = (float) Math.min(1.0, rms / 2200.0);
                double threshold = Math.max(210.0, Math.min(820.0, noiseFloor * 2.15));
                boolean isLoud = rms >= threshold;
                emitAmplitude(level, inSpeech || isLoud);

                boolean manualCommit = forceCommitFlag.getAndSet(false);
                if (!inSpeech) {
                    if (!isLoud) {
                        noiseFloor = noiseFloor * 0.92 + Math.max(50.0, Math.min(360.0, rms)) * 0.08;
                    }
                    short[] copy = new short[read];
                    System.arraycopy(frame, 0, copy, 0, read);
                    preRoll[preRollIdx] = copy;
                    preRollIdx = (preRollIdx + 1) % PRE_ROLL_FRAMES;

                    if (isLoud) {
                        inSpeech = true;
                        speechFrames = 1;
                        silenceFrames = 0;
                        utteranceLen = 0;
                        for (int i = 0; i < PRE_ROLL_FRAMES; i++) {
                            int idx = (preRollIdx + i) % PRE_ROLL_FRAMES;
                            short[] pr = preRoll[idx];
                            if (pr != null && utteranceLen + pr.length < utterance.length) {
                                System.arraycopy(pr, 0, utterance, utteranceLen, pr.length);
                                utteranceLen += pr.length;
                            }
                            preRoll[idx] = null;
                        }
                        setState(State.CAPTURING, "Hearing you…");
                    }
                } else {
                    if (utteranceLen + read < utterance.length) {
                        System.arraycopy(frame, 0, utterance, utteranceLen, read);
                        utteranceLen += read;
                    }
                    if (rms >= threshold * 0.65) {
                        speechFrames++;
                        silenceFrames = 0;
                    } else {
                        silenceFrames++;
                    }
                    if (manualCommit || silenceFrames >= SILENCE_END_FRAMES
                            || speechFrames + silenceFrames >= MAX_SPEECH_FRAMES) {
                        inSpeech = false;
                        int captured = utteranceLen;
                        int activeFrames = speechFrames;
                        utteranceLen = 0;
                        speechFrames = 0;
                        silenceFrames = 0;

                        if ((manualCommit || activeFrames >= MIN_SPEECH_FRAMES) && captured > SAMPLE_RATE / 4) {
                            byte[] wav = WavEncoder.encodePcm16Mono(utterance, captured, SAMPLE_RATE);
                            handleCloudWavUtterance(wav);
                        } else {
                            resumeListening();
                        }
                    }
                }
            }
            releaseAudioRecord();
        }, "OpenChat-CloudVoiceCapture");
        captureThread.start();
    }

    private void handleCloudWavUtterance(byte[] wavBytes) {
        interruptFlag.set(false);
        emitAmplitude(0f, false);
        setState(State.TRANSCRIBING, "Transcribing…");

        OpenRouterClient.ApiResult<String> stt = OpenRouterAudioClient.transcribeWav(
                keyStore.getApiKey(), keyStore.getVoiceSttModel(), wavBytes);

        if (!callActive.get() || muted || interruptFlag.get()) {
            resumeListening();
            return;
        }
        if (!stt.ok) {
            String err = stt.error == null ? "" : stt.error;
            if (err.contains("402") || err.toLowerCase(Locale.US).contains("balance")
                    || err.toLowerCase(Locale.US).contains("credit")) {
                switchToDeviceSttWithNotice(
                        "OpenRouter audio needs a $0.50 key limit — switched to free instant device mic.");
                return;
            }
            setNotice(shortError(err), true);
            resumeListening();
            return;
        }

        String text = stt.data == null ? "" : stt.data.trim();
        if (text.isEmpty()) {
            setNotice("Didn't catch any words — try again.", false);
            resumeListening();
            return;
        }
        processQuestionBlocking(text, turnToken.incrementAndGet());
    }

    private void switchToDeviceSttWithNotice(String msg) {
        cloudSttDisabledForSession = true;
        releaseAudioRecord();
        setNotice(msg, false);
        resumeListening();
    }

    // --- Shared Question -> Streaming LLM -> Sentence TTS Pipeline ---

    private void dispatchTranscribedTextAsync(final String rawTranscript) {
        final int myToken = turnToken.incrementAndGet();
        mainHandler.post(this::cancelDeviceSpeechListening);
        new Thread(() -> processQuestionBlocking(rawTranscript, myToken), "OpenChat-VoiceTurn").start();
    }

    private void processQuestionBlocking(String rawTranscript, int myToken) {
        interruptFlag.set(false);
        emitAmplitude(0f, false);

        String apiKey = keyStore.getApiKey();
        if (apiKey.isEmpty()) {
            setNotice("Missing OpenRouter API key. Open Settings to add it.", true);
            setState(State.ERROR, "Missing API key");
            return;
        }

        String question = SpeechUtils.applyWakePhrase(rawTranscript, keyStore.isVoiceWakePhraseEnabled());
        if (question == null || question.isEmpty()) {
            setNotice("Wake phrase is on — start with \"OpenChat…\" or \"Question…\".", false);
            resumeListening();
            return;
        }

        // Clear transient errors once a valid turn starts (keep calm fallback info notices visible!)
        if (lastNoticeIsError) setNotice("", false);
        playSoftCue(ToneGenerator.TONE_PROP_BEEP);

        // Persist user message inside the active chat thread (new chat or continuation!)
        if (activeConvId == null || db.getConversation(activeConvId) == null) {
            Models.Conversation conv = db.createConversation(ChatHelpers.deriveTitle(question), activeModelId);
            activeConvId = conv.id;
        }
        final String convId = activeConvId;
        db.addMessage(convId, Models.Message.ROLE_USER, question, null, Models.Message.STATUS_OK);
        emitConversationUpdated(convId, true);

        List<Models.Message> history = db.getMessages(convId);
        final Models.Message assistantMsg = db.addMessage(
                convId, Models.Message.ROLE_ASSISTANT, "", "", 0L, activeModelId, Models.Message.STATUS_STREAMING);

        setState(State.THINKING, "Thinking…");

        String userSys = keyStore.getSystemPrompt();
        String combinedSys = (userSys == null || userSys.trim().isEmpty())
                ? VOICE_SYSTEM_ADDENDUM
                : userSys.trim() + "\n\n" + VOICE_SYSTEM_ADDENDUM;

        final LinkedBlockingQueue<String> speakQueue = new LinkedBlockingQueue<>();
        final SpeechUtils.SentenceChunker chunker = new SpeechUtils.SentenceChunker();
        final CountDownLatch llmDone = new CountDownLatch(1);
        final boolean[] firstAudioStarted = {false};

        Thread ttsWorker = new Thread(() -> {
            try {
                while (callActive.get() && !interruptFlag.get() && !muted && turnToken.get() == myToken) {
                    String sentence = speakQueue.poll(120, TimeUnit.SECONDS);
                    if (sentence == null || POISON_SENTENCE.equals(sentence)) break;
                    if (sentence.trim().isEmpty()) continue;

                    if (!firstAudioStarted[0]) {
                        firstAudioStarted[0] = true;
                        setState(State.SPEAKING, "Speaking…");
                    }
                    speakSentenceBlocking(sentence, myToken);
                }
            } catch (InterruptedException ignored) {}
        }, "OpenChat-VoiceTTS");
        ttsWorker.start();

        activeStream = OpenRouterClient.streamChat(
                apiKey, activeModelId, combinedSys, SecureKeyStore.REASONING_LOW, history,
                new OpenRouterClient.StreamListener() {
                    @Override public void onReasoningDelta(String chunk) {}

                    @Override
                    public void onDelta(String chunk) {
                        if (interruptFlag.get() || turnToken.get() != myToken) return;
                        List<String> ready = chunker.append(chunk);
                        for (String s : ready) {
                            speakQueue.offer(s);
                        }
                    }

                    @Override
                    public void onComplete(String fullText, String fullReasoning, long reasoningMs) {
                        String tail = chunker.flush();
                        if (!tail.isEmpty()) speakQueue.offer(tail);
                        speakQueue.offer(POISON_SENTENCE);

                        db.updateMessage(assistantMsg.id, fullText, fullReasoning, reasoningMs, Models.Message.STATUS_OK);
                        emitConversationUpdated(convId, true);
                        llmDone.countDown();
                    }

                    @Override
                    public void onStopped(String partialText, String partialReasoning, long reasoningMs) {
                        speakQueue.clear();
                        speakQueue.offer(POISON_SENTENCE);
                        db.updateMessage(assistantMsg.id, partialText, partialReasoning, reasoningMs, Models.Message.STATUS_STOPPED);
                        emitConversationUpdated(convId, false);
                        llmDone.countDown();
                    }

                    @Override
                    public void onError(String message, String partialText, String partialReasoning, long reasoningMs) {
                        speakQueue.clear();
                        String spokenErr = (partialText != null && !partialText.isEmpty())
                                ? partialText : "Sorry, I hit an error: " + shortError(message);
                        setNotice(shortError(message), true);
                        speakQueue.offer(SpeechUtils.markdownToSpeech(spokenErr));
                        speakQueue.offer(POISON_SENTENCE);
                        db.updateMessage(assistantMsg.id,
                                (partialText != null && !partialText.isEmpty()) ? partialText : message,
                                partialReasoning, reasoningMs,
                                (partialText != null && !partialText.isEmpty()) ? Models.Message.STATUS_STOPPED : Models.Message.STATUS_ERROR);
                        emitConversationUpdated(convId, true);
                        llmDone.countDown();
                    }
                });

        try {
            llmDone.await(150, TimeUnit.SECONDS);
            ttsWorker.join(90_000);
        } catch (InterruptedException ignored) {}

        activeStream = null;
        if (callActive.get() && turnToken.get() == myToken) {
            resumeListening();
        }
    }

    private void speakSentenceBlocking(String sentence, int myToken) {
        if (interruptFlag.get() || !callActive.get() || muted || turnToken.get() != myToken) return;

        boolean tryCloudTts = !cloudTtsDisabledForSession
                && SecureKeyStore.VOICE_ENGINE_OPENROUTER.equals(keyStore.getVoiceEngine());
        if (tryCloudTts) {
            String primaryModel = keyStore.getVoiceTtsModel();
            OpenRouterClient.ApiResult<byte[]> tts = OpenRouterAudioClient.synthesizeSpeechMp3(
                    keyStore.getApiKey(), primaryModel, keyStore.getVoiceTtsVoice(), sentence);

            if (!tts.ok && tts.error != null && tts.error.contains("402")) {
                cloudTtsDisabledForSession = true;
                setNotice("OpenRouter TTS needs a $0.50 key limit — using crisp device voice.", false);
            } else if (!tts.ok && !OpenRouterAudioClient.FALLBACK_TTS_MODEL.equals(primaryModel)
                    && !interruptFlag.get() && callActive.get() && !muted) {
                tts = OpenRouterAudioClient.synthesizeSpeechMp3(
                        keyStore.getApiKey(), OpenRouterAudioClient.FALLBACK_TTS_MODEL, "", sentence);
            }

            if (interruptFlag.get() || !callActive.get() || muted || turnToken.get() != myToken) return;
            if (tts.ok && tts.data != null && tts.data.length > 0 && playMp3BytesBlocking(tts.data)) {
                return;
            }
            if (!cloudTtsDisabledForSession && !tts.ok) {
                cloudTtsDisabledForSession = true;
                setNotice("Cloud voice busy — switched to device voice.", false);
            }
        }
        speakLocalTtsBlocking(sentence);
    }

    private boolean playMp3BytesBlocking(byte[] mp3Bytes) {
        File tempFile = null;
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        try {
            tempFile = File.createTempFile("or_tts_", ".mp3", getCacheDir());
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                fos.write(mp3Bytes);
                fos.flush();
            }

            final MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(tempFile.getAbsolutePath());
            mp.setOnCompletionListener(p -> { ok[0] = true; done.countDown(); });
            mp.setOnErrorListener((p, what, extra) -> { done.countDown(); return true; });
            mp.prepare();
            if (interruptFlag.get() || !callActive.get() || muted) return true;
            mp.start();
            done.await(60, TimeUnit.SECONDS);
            return ok[0] || interruptFlag.get();
        } catch (Throwable ignored) {
            return false;
        } finally {
            MediaPlayer mp = mediaPlayer;
            if (mp != null) {
                try { mp.release(); } catch (Throwable ignored) {}
                mediaPlayer = null;
            }
            if (tempFile != null) tempFile.delete();
        }
    }

    private void speakLocalTtsBlocking(String text) {
        TextToSpeech tts = localTts;
        if (tts == null || !localTtsReady || interruptFlag.get() || !callActive.get() || muted) {
            if (!localTtsReady) {
                setNotice("Device Text-to-Speech unavailable. Check Android TTS settings.", true);
            }
            return;
        }
        final String uttId = "or_utt_" + System.nanoTime();
        final CountDownLatch done = new CountDownLatch(1);
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) {}
            @Override public void onDone(String utteranceId) {
                if (uttId.equals(utteranceId)) done.countDown();
            }
            @Override @Deprecated public void onError(String utteranceId) {
                if (uttId.equals(utteranceId)) done.countDown();
            }
            @Override public void onError(String utteranceId, int errorCode) {
                if (uttId.equals(utteranceId)) done.countDown();
            }
        });
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId);
        try { done.await(45, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    private void initLocalTts() {
        try {
            localTts = new TextToSpeech(this, status -> {
                if (status == TextToSpeech.SUCCESS && localTts != null) {
                    localTts.setLanguage(Locale.getDefault());
                    localTts.setSpeechRate(1.04f);
                    localTts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                    localTtsReady = true;
                }
            });
        } catch (Throwable ignored) {}
    }

    private String defaultListeningLabel() {
        return keyStore.isVoiceWakePhraseEnabled()
                ? "Say \"OpenChat…\""
                : "Listening…";
    }

    private void resumeListening() {
        if (!callActive.get()) return;
        setPartial("");
        if (muted) {
            setState(State.MUTED, "Muted");
        } else {
            setState(State.LISTENING, defaultListeningLabel());
            startActiveSttEngine();
        }
    }

    private void playSoftCue(int toneType) {
        if (!keyStore.isVoiceAudioCuesEnabled()) return;
        new Thread(() -> {
            ToneGenerator tg = null;
            try {
                tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 22);
                tg.startTone(toneType, 55);
                Thread.sleep(90);
            } catch (Throwable ignored) {
            } finally {
                if (tg != null) {
                    try { tg.release(); } catch (Throwable ignored) {}
                }
            }
        }).start();
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .build();
            audioManager.requestAudioFocus(focusRequest);
        } catch (Throwable ignored) {}
    }

    private void abandonAudioFocus() {
        if (audioManager == null || focusRequest == null) return;
        try { audioManager.abandonAudioFocusRequest(focusRequest); } catch (Throwable ignored) {}
        focusRequest = null;
    }

    private void releaseAudioRecord() {
        AudioRecord rec = audioRecord;
        audioRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
        }
    }

    private void setState(final State state, final String status) {
        currentState = state;
        currentStatusText = status;
        updateNotification(status);
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onStateChanged(state, status);
        });
    }

    private void setPartial(final String text) {
        lastPartialTranscript = text == null ? "" : text;
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onPartialTranscript(lastPartialTranscript);
        });
    }

    private void setNotice(final String msg, final boolean isError) {
        lastNoticeMessage = msg == null ? "" : msg;
        lastNoticeIsError = isError;
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onNotice(lastNoticeMessage, isError);
        });
    }

    private void emitAmplitude(final float level01, final boolean speechDetected) {
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onAmplitude(level01, speechDetected);
        });
    }

    private void emitConversationUpdated(final String convId, final boolean isNewMessage) {
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onConversationUpdated(convId, isNewMessage);
        });
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Voice Chat Mode", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Keeps OpenChat listening in the background like a call");
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private void updateNotification(String statusText) {
        if (!running) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(statusText));
    }

    private Notification buildNotification(String statusText) {
        Intent openIntent = new Intent(this, ChatActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent muteIntent = new Intent(this, VoiceCallService.class).setAction(ACTION_TOGGLE_MUTE);
        PendingIntent mutePi = PendingIntent.getService(
                this, 1, muteIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, VoiceCallService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 2, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_voice)
                .setContentTitle("OpenChat Voice")
                .setContentText(statusText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(getColor(R.color.accent))
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(
                        null, muted ? "Unmute" : "Mute", mutePi).build())
                .addAction(new Notification.Action.Builder(
                        null, "End", stopPi).build())
                .build();
    }

    private static String shortError(String err) {
        if (err == null || err.isEmpty()) return "Try again.";
        return err.length() > 120 ? err.substring(0, 117) + "…" : err;
    }
}
