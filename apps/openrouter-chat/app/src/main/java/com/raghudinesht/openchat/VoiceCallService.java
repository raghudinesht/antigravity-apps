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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background Foreground Service powering hands-free Voice Chat Mode.
 *
 * Designed as an integral part of the active chat thread (new chat or continuation):
 *   1. 16 kHz PCM capture (MIC source fallback if VOICE_RECOGNITION unavailable/silent)
 *      with responsive adaptive VAD + manual "Send now" trigger.
 *   2. OpenRouter Free STT (fish-audio/transcribe-2-pro:free) purely in memory.
 *   3. OpenRouter LLM streaming SSE persisted live to ChatDatabase.
 *   4. Sentence-by-sentence TTS via OpenRouter Free (fish-audio/s3-pro:free -> s2.1-pro-free:free)
 *      with automatic fallback to Android on-device TextToSpeech (USAGE_MEDIA for reliable volume).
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
        void onErrorNotice(String errorMessage);
        void onConversationUpdated(String conversationId, boolean isNewMessage);
        void onCallEnded();
    }

    public static final String ACTION_START = "com.raghudinesht.openchat.voice.START";
    public static final String ACTION_STOP = "com.raghudinesht.openchat.voice.STOP";
    public static final String ACTION_TOGGLE_MUTE = "com.raghudinesht.openchat.voice.TOGGLE_MUTE";
    public static final String ACTION_INTERRUPT = "com.raghudinesht.openchat.voice.INTERRUPT";
    public static final String ACTION_COMMIT_UTTERANCE = "com.raghudinesht.openchat.voice.COMMIT";
    public static final String ACTION_SET_CONV = "com.raghudinesht.openchat.voice.SET_CONV";
    public static final String EXTRA_CONV_ID = "extra_conv_id";
    public static final String EXTRA_MODEL_ID = "extra_model_id";

    private static final String CHANNEL_ID = "openchat_voice_call";
    private static final int NOTIF_ID = 4102;

    private static final int SAMPLE_RATE = 16_000;
    private static final int CHUNK_SAMPLES = 1_600;   // 100 ms per frame
    private static final int PRE_ROLL_FRAMES = 5;     // 500 ms pre-roll so first syllable isn't clipped
    private static final int SILENCE_END_FRAMES = 11; // ~1.1 s silence ends utterance
    private static final int MIN_SPEECH_FRAMES = 2;   // allow short queries ("Hi", "Yes")
    private static final int MAX_SPEECH_FRAMES = 450; // max 45 s single question

    private static final String VOICE_SYSTEM_ADDENDUM =
            "You are in a live voice conversation with the user while they work on other tasks (such as reading papers). "
                    + "Respond naturally in concise, clear, plain spoken English—typically 2 to 5 sentences unless asked for detail. "
                    + "Avoid markdown formatting, code fences, bullet symbols, tables, and raw URLs.";

    private static final String POISON_SENTENCE = "\u0000__END__\u0000";

    // Shared state for UI dock sync
    private static volatile Listener activeListener;
    private static volatile boolean running = false;
    private static volatile State currentState = State.IDLE;
    private static volatile String currentStatusText = "Idle";
    private static volatile String lastErrorNotice = "";
    private static volatile String activeConvId = null;
    private static volatile boolean muted = false;

    public static boolean isRunning() { return running; }
    public static State getCurrentState() { return currentState; }
    public static String getCurrentStatusText() { return currentStatusText; }
    public static String getLastErrorNotice() { return lastErrorNotice; }
    public static String getActiveConversationId() { return activeConvId; }
    public static boolean isMuted() { return muted; }

    public static void setListener(Listener listener) {
        activeListener = listener;
        if (listener != null && running) {
            listener.onStateChanged(currentState, currentStatusText);
            listener.onErrorNotice(lastErrorNotice);
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean callActive = new AtomicBoolean(false);
    private final AtomicBoolean interruptFlag = new AtomicBoolean(false);
    private final AtomicBoolean forceCommitFlag = new AtomicBoolean(false);

    private SecureKeyStore keyStore;
    private ChatDatabase db;
    private String activeModelId = SecureKeyStore.FALLBACK_DEFAULT_MODEL;

    private Thread captureThread;
    private volatile AudioRecord audioRecord;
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
        if (intent == null) {
            return START_NOT_STICKY;
        }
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
            forceCommitFlag.set(true);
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
            lastErrorNotice = "";
            emitErrorNotice("");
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
            lastErrorNotice = "";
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
        if (localTts != null) {
            try { localTts.stop(); localTts.shutdown(); } catch (Throwable ignored) {}
            localTts = null;
        }
        super.onDestroy();
    }

    private void startCall() {
        if (!keyStore.hasApiKey()) {
            setErrorNotice("Add your OpenRouter API key in Settings first.");
            setState(State.ERROR, "Missing API key");
            stopSelf();
            return;
        }

        running = true;
        muted = false;
        callActive.set(true);
        forceCommitFlag.set(false);
        setErrorNotice("");

        String initialStatus = defaultListeningLabel();
        Notification notif = buildNotification(initialStatus);
        try {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (Throwable t) {
            running = false;
            callActive.set(false);
            setErrorNotice("Microphone service blocked: " + t.getMessage());
            setState(State.ERROR, "Service blocked");
            stopSelf();
            return;
        }

        requestAudioFocus();
        setState(State.LISTENING, initialStatus);
        startCaptureLoop();
    }

    private void stopCall() {
        stopCallInternal();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void stopCallInternal() {
        callActive.set(false);
        forceCommitFlag.set(false);
        interruptSpeakingOrThinking();
        running = false;
        muted = false;
        releaseAudioRecord();
        abandonAudioFocus();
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
            interruptSpeakingOrThinking();
            setState(State.MUTED, "Muted · Tap to resume");
        } else {
            resumeListening();
        }
    }

    private void interruptSpeakingOrThinking() {
        interruptFlag.set(true);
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

    private AudioRecord openAudioRecordWithFallback(int audioSource, int bufBytes) {
        try {
            AudioRecord rec = new AudioRecord(
                    audioSource,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes);
            if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording();
                if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    return rec;
                }
            }
            rec.release();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void startCaptureLoop() {
        captureThread = new Thread(() -> {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, CHUNK_SAMPLES * 6);

            // Try VOICE_RECOGNITION first, then fall back to raw MIC for devices where AGC mutes input.
            AudioRecord rec = openAudioRecordWithFallback(MediaRecorder.AudioSource.MIC, bufBytes);
            boolean usingFallbackMic = (rec != null);
            if (rec == null) {
                rec = openAudioRecordWithFallback(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes);
                usingFallbackMic = false;
            }
            if (rec == null) {
                setErrorNotice("Could not open microphone. Check mic permission or close other recording apps.");
                setState(State.ERROR, "Microphone unavailable");
                mainHandler.post(this::stopCall);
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
            int zeroFrameStreak = 0;

            while (callActive.get()) {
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
                    zeroFrameStreak++;
                    if (zeroFrameStreak == 30 && usingFallbackMic) {
                        // Some devices silence MIC during certain audio states; retry VOICE_RECOGNITION once.
                        releaseAudioRecord();
                        AudioRecord alt = openAudioRecordWithFallback(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes);
                        if (alt != null) {
                            rec = alt;
                            audioRecord = alt;
                            usingFallbackMic = false;
                            zeroFrameStreak = 0;
                            continue;
                        }
                    } else if (zeroFrameStreak == 40) {
                        setErrorNotice("Microphone is sending silence (check mute switch or Android mic toggle).");
                    }
                } else {
                    zeroFrameStreak = 0;
                }

                // Scale RMS generously so normal speaking voice visibly moves the meter (100–3500 RMS).
                float level = (float) Math.min(1.0, rms / 2200.0);

                // Responsive adaptive threshold: quiet rooms trigger around ~210 RMS; noisy rooms cap at ~800.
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
                    } else if (manualCommit) {
                        setErrorNotice("No speech detected yet — try speaking closer to the mic.");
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

                    boolean reachedSilence = silenceFrames >= SILENCE_END_FRAMES;
                    boolean reachedMax = speechFrames + silenceFrames >= MAX_SPEECH_FRAMES;

                    if (manualCommit || reachedSilence || reachedMax) {
                        inSpeech = false;
                        int captured = utteranceLen;
                        int activeFrames = speechFrames;
                        utteranceLen = 0;
                        speechFrames = 0;
                        silenceFrames = 0;

                        if ((manualCommit || activeFrames >= MIN_SPEECH_FRAMES) && captured > SAMPLE_RATE / 4) {
                            byte[] wav = WavEncoder.encodePcm16Mono(utterance, captured, SAMPLE_RATE);
                            handleUtterance(wav);
                        } else {
                            resumeListening();
                        }
                    }
                }
            }
            releaseAudioRecord();
        }, "OpenChat-VoiceCapture");
        captureThread.start();
    }

    private void handleUtterance(byte[] wavBytes) {
        interruptFlag.set(false);
        emitAmplitude(0f, false);

        String apiKey = keyStore.getApiKey();
        if (apiKey.isEmpty()) {
            setErrorNotice("Missing OpenRouter API key. Open Settings to add it.");
            setState(State.ERROR, "Missing API key");
            return;
        }

        // 1. Speech-to-Text via OpenRouter Free STT
        setState(State.TRANSCRIBING, "Transcribing…");
        OpenRouterClient.ApiResult<String> stt = OpenRouterAudioClient.transcribeWav(
                apiKey, keyStore.getVoiceSttModel(), wavBytes);

        if (!callActive.get() || muted || interruptFlag.get()) {
            resumeListening();
            return;
        }
        if (!stt.ok) {
            setErrorNotice(shortError(stt.error));
            resumeListening();
            return;
        }

        String rawTranscript = stt.data == null ? "" : stt.data.trim();
        if (rawTranscript.isEmpty()) {
            setErrorNotice("Didn't catch any words — try again.");
            resumeListening();
            return;
        }

        String question = SpeechUtils.applyWakePhrase(rawTranscript, keyStore.isVoiceWakePhraseEnabled());
        if (question == null || question.isEmpty()) {
            setErrorNotice("Wake phrase enabled — say \"OpenChat…\" or \"Question…\" first.");
            resumeListening();
            return;
        }

        // Clear any old error once speech succeeds!
        setErrorNotice("");
        playSoftCue(ToneGenerator.TONE_PROP_BEEP);

        // 2. Persist user question in the active chat thread (continuation or new chat!)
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

        // 3. Stream LLM reply & speak sentence-by-sentence concurrently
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
                while (callActive.get() && !interruptFlag.get() && !muted) {
                    String sentence = speakQueue.poll(120, TimeUnit.SECONDS);
                    if (sentence == null || POISON_SENTENCE.equals(sentence)) break;
                    if (sentence.trim().isEmpty()) continue;

                    if (!firstAudioStarted[0]) {
                        firstAudioStarted[0] = true;
                        setState(State.SPEAKING, "Speaking…");
                    }
                    speakSentenceBlocking(sentence);
                }
            } catch (InterruptedException ignored) {
            }
        }, "OpenChat-VoiceTTS");
        ttsWorker.start();

        activeStream = OpenRouterClient.streamChat(
                apiKey, activeModelId, combinedSys, SecureKeyStore.REASONING_LOW, history,
                new OpenRouterClient.StreamListener() {
                    @Override
                    public void onReasoningDelta(String chunk) {}

                    @Override
                    public void onDelta(String chunk) {
                        if (interruptFlag.get()) return;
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
                        setErrorNotice(shortError(message));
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
        } catch (InterruptedException ignored) {
        }

        activeStream = null;
        if (callActive.get()) {
            resumeListening();
        }
    }

    private void speakSentenceBlocking(String sentence) {
        if (interruptFlag.get() || !callActive.get() || muted) return;

        boolean useOpenRouterTts = SecureKeyStore.VOICE_ENGINE_OPENROUTER.equals(keyStore.getVoiceEngine());
        if (useOpenRouterTts) {
            String primaryModel = keyStore.getVoiceTtsModel();
            String voice = keyStore.getVoiceTtsVoice();
            OpenRouterClient.ApiResult<byte[]> tts = OpenRouterAudioClient.synthesizeSpeechMp3(
                    keyStore.getApiKey(), primaryModel, voice, sentence);

            if (!tts.ok && !OpenRouterAudioClient.FALLBACK_TTS_MODEL.equals(primaryModel)
                    && !interruptFlag.get() && callActive.get() && !muted) {
                // Retry once on secondary free Fish Audio TTS model.
                tts = OpenRouterAudioClient.synthesizeSpeechMp3(
                        keyStore.getApiKey(), OpenRouterAudioClient.FALLBACK_TTS_MODEL, "", sentence);
            }

            if (interruptFlag.get() || !callActive.get() || muted) return;
            if (tts.ok && tts.data != null && tts.data.length > 0) {
                if (playMp3BytesBlocking(tts.data)) {
                    return;
                }
            } else if (!tts.ok) {
                setErrorNotice("Cloud TTS unavailable — using device voice.");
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
            mp.setOnCompletionListener(p -> {
                ok[0] = true;
                done.countDown();
            });
            mp.setOnErrorListener((p, what, extra) -> {
                done.countDown();
                return true;
            });
            mp.prepare();
            if (interruptFlag.get() || !callActive.get() || muted) {
                return true;
            }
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
            if (tempFile != null) {
                tempFile.delete();
            }
        }
    }

    private void speakLocalTtsBlocking(String text) {
        TextToSpeech tts = localTts;
        if (tts == null || !localTtsReady || interruptFlag.get() || !callActive.get() || muted) {
            if (!localTtsReady) {
                setErrorNotice("Device Text-to-Speech engine unavailable. Check Settings > Accessibility/TTS.");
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
                    localTts.setSpeechRate(1.03f);
                    localTts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                    localTtsReady = true;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private String defaultListeningLabel() {
        return keyStore.isVoiceWakePhraseEnabled()
                ? "Listening · Say \"OpenChat…\""
                : "Listening… speak anytime";
    }

    private void resumeListening() {
        if (!callActive.get()) return;
        if (muted) {
            setState(State.MUTED, "Muted · Tap to resume");
        } else {
            setState(State.LISTENING, defaultListeningLabel());
        }
    }

    private void playSoftCue(int toneType) {
        if (!keyStore.isVoiceAudioCuesEnabled()) return;
        new Thread(() -> {
            ToneGenerator tg = null;
            try {
                tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 24);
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
        } catch (Throwable ignored) {
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || focusRequest == null) return;
        try {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } catch (Throwable ignored) {
        }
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

    private void setErrorNotice(final String msg) {
        lastErrorNotice = msg == null ? "" : msg;
        emitErrorNotice(lastErrorNotice);
    }

    private void emitErrorNotice(final String msg) {
        mainHandler.post(() -> {
            Listener l = activeListener;
            if (l != null) l.onErrorNotice(msg);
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
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(statusText));
        }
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
                .setContentTitle("OpenChat Voice Chat")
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
        return err.length() > 110 ? err.substring(0, 107) + "…" : err;
    }
}
