package com.hermesvoice.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import com.hermesvoice.app.core.PlannerApiClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service orchestrating one-shot voice sessions:
 * BT_SCO mic -> Russian STT -> release to Hi-Fi A2DP -> Planner/Hermes -> Russian TTS -> auto-close.
 */
public final class VoiceSessionService extends Service {
    public static final String ACTION_START_VOICE = "com.hermesvoice.app.START_VOICE";
    public static final String ACTION_INTERRUPT = "com.hermesvoice.app.INTERRUPT";
    public static final String ACTION_PREVIEW_VOICE = "com.hermesvoice.app.PREVIEW_VOICE";
    public static final String EXTRA_PREVIEW_VOICE = "voice";
    public static final String EXTRA_PREVIEW_SYS_VOICE = "sys_voice";
    public static final String EXTRA_PREVIEW_SPEED = "speed";

    public static final String ACTION_STATE = "com.hermesvoice.app.STATE";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_QUESTION = "question";
    public static final String EXTRA_ANSWER = "answer";

    public static final String ST_IDLE = "IDLE";
    public static final String ST_CONNECTING = "CONNECTING";
    public static final String ST_LISTENING = "LISTENING";
    public static final String ST_THINKING = "THINKING";
    public static final String ST_SPEAKING = "SPEAKING";
    public static final String ST_DONE = "DONE";
    public static final String ST_ERROR = "ERROR";

    private static final String CHANNEL_ID = "hermes_voice_session";
    private static final int NOTIF_ID = 4201;
    private static volatile VoiceSessionService activeInstance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newCachedThreadPool();
    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private volatile String currentState = ST_IDLE;
    private volatile String currentMessage = "";
    private volatile String currentQuestion = "";
    private volatile String currentAnswer = "";
    private volatile PlannerApiClient.CancelFlag activeCancel;
    private volatile AtomicBoolean activeRecStop;

    private SecurePrefs prefs;
    private AudioRouter audioRouter;
    private PlaybackInterruptSession interruptSession;
    private SpeechPlayer speechPlayer;
    private SpeechRecognizer recognizer;
    private PowerManager.WakeLock wakeLock;
    private String lastPartial = "";

    public static void startVoice(Context ctx) {
        Intent i = new Intent(ctx, VoiceSessionService.class);
        i.setAction(ACTION_START_VOICE);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void interrupt(Context ctx) {
        VoiceSessionService inst = activeInstance;
        if (inst != null) {
            inst.handleInterrupt(true);
        }
    }

    public static void finishListeningNow() {
        VoiceSessionService inst = activeInstance;
        if (inst != null && ST_LISTENING.equals(inst.currentState)) {
            inst.stopListeningEarly();
        }
    }

    public static String getCurrentState() {
        VoiceSessionService inst = activeInstance;
        return inst == null ? ST_IDLE : inst.currentState;
    }

    public static String[] getCurrentStateSnapshot() {
        VoiceSessionService inst = activeInstance;
        if (inst == null) return null;
        return new String[]{inst.currentState, inst.currentMessage, inst.currentQuestion, inst.currentAnswer};
    }

    public static void previewVoice(Context ctx, String voice, String sysVoice, float speed) {
        Intent i = new Intent(ctx, VoiceSessionService.class);
        i.setAction(ACTION_PREVIEW_VOICE);
        i.putExtra(EXTRA_PREVIEW_VOICE, voice);
        i.putExtra(EXTRA_PREVIEW_SYS_VOICE, sysVoice);
        i.putExtra(EXTRA_PREVIEW_SPEED, speed);
        ctx.startForegroundService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        prefs = new SecurePrefs(this);
        audioRouter = new AudioRouter(this);
        interruptSession = new PlaybackInterruptSession(this);
        speechPlayer = new SpeechPlayer(this);
        ensureChannel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : String.valueOf(intent.getAction());
        if (ACTION_INTERRUPT.equals(action)) {
            handleInterrupt(true);
            return START_NOT_STICKY;
        }
        if (ACTION_PREVIEW_VOICE.equals(action)) {
            String v = intent.getStringExtra(EXTRA_PREVIEW_VOICE);
            String sv = intent.getStringExtra(EXTRA_PREVIEW_SYS_VOICE);
            float sp = intent.getFloatExtra(EXTRA_PREVIEW_SPEED, 1.05f);
            startPreview(v, sv, sp);
            return START_NOT_STICKY;
        }
        if (ACTION_START_VOICE.equals(action)) {
            if (ST_LISTENING.equals(currentState)) {
                beginForegroundSafe("Обрабатываю...", false);
                stopListeningEarly();
            } else {
                startNewVoiceTurn();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        handleInterrupt(false);
        speechPlayer.shutdown();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void beginForegroundSafe(String statusText, boolean includeMic) {
        try {
            Notification n = buildNotification(statusText);
            if (Build.VERSION.SDK_INT >= 34) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (includeMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIF_ID, n, type);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception ignored) {}
    }

    private synchronized void acquireTurnWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hermesvoice:turn");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) wakeLock.acquire(120000L);
        } catch (Exception ignored) {}
    }

    private synchronized void releaseTurnWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
    }

    private void startNewVoiceTurn() {
        cancelRunningWork(false);
        final int gen = sessionGen.incrementAndGet();
        lastPartial = "";

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            beginForegroundSafe("Нет доступа к микрофону", false);
            emitState(ST_ERROR, "Разреши доступ к микрофону в приложении", "", "");
            finishServiceLater(gen, 1200L);
            return;
        }
        if (!prefs.hasBearerKey() || prefs.getBaseUrl().isEmpty()) {
            beginForegroundSafe("Нужна настройка", false);
            emitState(ST_ERROR, "Сначала настрой адрес и ключ в Hermes Voice", "", "");
            finishServiceLater(gen, 1500L);
            return;
        }

        beginForegroundSafe("Подключаю микрофон...", true);
        acquireTurnWakeLock();
        emitState(ST_CONNECTING, "Подключаю наушники...", "", "");

        worker.execute(() -> {
            if (gen != sessionGen.get()) return;
            audioRouter.requestFocusForSession();
            boolean btConnected = audioRouter.isBluetoothHeadsetConnected();
            if (btConnected) {
                audioRouter.routeBluetoothMic(gen, 480L);
            }
            if (gen != sessionGen.get()) {
                audioRouter.releaseBluetoothMicToStereo(gen, 0L);
                return;
            }
            audioRouter.playCueReady();
            try { Thread.sleep(60L); } catch (InterruptedException ignored) {}
            if (gen != sessionGen.get()) return;

            if (SecurePrefs.STT_SERVER.equals(prefs.getSttMode())
                && PlannerApiClient.MODE_PLANNER.equals(prefs.getMode())) {
                runServerAudioStt(gen);
            } else {
                mainHandler.post(() -> startDeviceSpeechRecognizer(gen));
            }
        });
    }

    private void startDeviceSpeechRecognizer(final int gen) {
        if (gen != sessionGen.get()) return;
        destroyRecognizerOnMain();
        ComponentName svcComp = findExternalRecognitionService();
        try {
            recognizer = (svcComp != null)
                ? SpeechRecognizer.createSpeechRecognizer(this, svcComp)
                : SpeechRecognizer.createSpeechRecognizer(this);
        } catch (Exception e) {
            recognizer = null;
        }
        if (recognizer == null) {
            if (PlannerApiClient.MODE_PLANNER.equals(prefs.getMode())) {
                worker.execute(() -> runServerAudioStt(gen));
            } else {
                failTurn(gen, "На телефоне нет службы распознавания речи");
            }
            return;
        }
        emitState(ST_LISTENING, "Слушаю...", "", "");
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {
                if (gen == sessionGen.get()) {
                    emitState(ST_THINKING, "Распознаю...", lastPartial, "");
                }
            }
            @Override public void onPartialResults(Bundle partialResults) {
                if (gen != sessionGen.get()) return;
                String p = firstMatch(partialResults);
                if (!p.isEmpty()) {
                    lastPartial = p;
                    emitState(ST_LISTENING, "Слушаю...", p, "");
                }
            }
            @Override public void onResults(Bundle results) {
                if (gen != sessionGen.get()) return;
                String text = firstMatch(results);
                if (text.isEmpty()) text = lastPartial;
                destroyRecognizerOnMain();
                if (text.isEmpty()) {
                    failTurn(gen, "Ничего не услышал");
                } else {
                    onSpeechCaptured(gen, text, null);
                }
            }
            @Override public void onError(int error) {
                if (gen != sessionGen.get()) return;
                destroyRecognizerOnMain();
                if (!lastPartial.isEmpty() && (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)) {
                    onSpeechCaptured(gen, lastPartial, null);
                    return;
                }
                boolean serverFallbackErr = (error == SpeechRecognizer.ERROR_AUDIO
                    || error == SpeechRecognizer.ERROR_CLIENT
                    || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                    || error == SpeechRecognizer.ERROR_NETWORK
                    || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                    || error == SpeechRecognizer.ERROR_SERVER
                    || error == 11 // ERROR_SERVER_DISCONNECTED
                    || error == 12 // ERROR_LANGUAGE_NOT_SUPPORTED
                    || error == 13); // ERROR_LANGUAGE_UNAVAILABLE
                if (serverFallbackErr && PlannerApiClient.MODE_PLANNER.equals(prefs.getMode())) {
                    worker.execute(() -> runServerAudioStt(gen));
                    return;
                }
                String msg = (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    ? "Не расслышал фразу"
                    : "Ошибка микрофона (" + error + ")";
                failTurn(gen, msg);
            }
            @Override public void onEvent(int eventType, Bundle params) {}
        });

        Intent recIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        recIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        recIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
        recIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU");
        recIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        recIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        recIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L);
        recIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L);
        try {
            recognizer.startListening(recIntent);
            // Hard 18s watchdog so a silent or wedged SpeechRecognizer never drains battery/WakeLock.
            mainHandler.postDelayed(() -> {
                if (gen == sessionGen.get() && ST_LISTENING.equals(currentState)) {
                    destroyRecognizerOnMain();
                    if (!lastPartial.isEmpty()) {
                        onSpeechCaptured(gen, lastPartial, null);
                    } else {
                        failTurn(gen, "Ничего не услышал", false);
                    }
                }
            }, 18000L);
        } catch (Exception e) {
            destroyRecognizerOnMain();
            if (PlannerApiClient.MODE_PLANNER.equals(prefs.getMode())) {
                worker.execute(() -> runServerAudioStt(gen));
            } else {
                failTurn(gen, "Не удалось запустить микрофон");
            }
        }
    }

    private void runServerAudioStt(final int gen) {
        if (gen != sessionGen.get()) return;
        emitState(ST_LISTENING, "Слушаю (запись)...", "", "");
        AtomicBoolean stop = new AtomicBoolean(false);
        activeRecStop = stop;
        byte[] wav = PcmWavRecorder.recordUntilSilence(stop, null);
        activeRecStop = null;
        if (gen != sessionGen.get()) return;
        if (wav == null || wav.length < 1000) {
            failTurn(gen, "Ничего не услышал");
            return;
        }
        onSpeechCaptured(gen, "", wav);
    }

    private void stopListeningEarly() {
        AtomicBoolean rs = activeRecStop;
        if (rs != null) {
            rs.set(true);
            return;
        }
        mainHandler.post(() -> {
            if (recognizer != null) {
                try { recognizer.stopListening(); } catch (Exception ignored) {}
            }
        });
    }

    private void onSpeechCaptured(final int gen, final String spokenText, final byte[] wavFallback) {
        final PlannerApiClient.CancelFlag cancel = new PlannerApiClient.CancelFlag();
        activeCancel = cancel;
        worker.execute(() -> {
            if (gen != sessionGen.get() || cancel.isCancelled()) return;
            // Drop HFP/SCO immediately so reply plays over Hi-Fi stereo A2DP.
            audioRouter.releaseBluetoothMicToStereo(gen, 160L);
            if (gen != sessionGen.get() || cancel.isCancelled()) return;

            audioRouter.playCueAccepted();
            mainHandler.post(() -> { if (gen == sessionGen.get()) beginForegroundSafe("Отправляю в планер...", false); });
            emitState(ST_THINKING, "Думаю...", spokenText.isEmpty() ? "Обрабатываю запись..." : spokenText, "");
            interruptSession.activate(() -> handleInterrupt(true));

            try {
                PlannerApiClient.Config cfg = prefs.toApiConfig();
                PlannerApiClient api = new PlannerApiClient(cfg);
                PlannerApiClient.TurnResult tr;
                if (wavFallback != null) {
                    tr = api.sendAudioTurn(wavFallback, ".wav", prefs.isAlsoTelegram(), cancel);
                } else {
                    String prevId = PlannerApiClient.MODE_HERMES.equals(cfg.mode) ? prefs.getRecentHermesResponseId() : "";
                    tr = api.sendTextTurn(spokenText, prefs.isAlsoTelegram(), prevId, cancel);
                }
                if (gen != sessionGen.get() || cancel.isCancelled()) return;

                String qText = tr.transcript.isEmpty() ? spokenText : tr.transcript;
                String aText = tr.reply.isEmpty() ? "Готово." : tr.reply;
                if (!tr.responseId.isEmpty()) {
                    prefs.saveHermesResponseId(tr.responseId);
                }
                prefs.saveLastDialogue(qText, aText);

                mainHandler.post(() -> { if (gen == sessionGen.get()) beginForegroundSafe("Отвечаю...", false); });
                emitState(ST_SPEAKING, "Отвечаю (1 тап для паузы)", qText, aText);
                speechPlayer.speakReply(
                    aText,
                    api,
                    cfg.mode,
                    prefs.getVoice(),
                    prefs.getSystemVoiceName(),
                    prefs.getSpeechSpeed(),
                    cancel
                );
                if (gen != sessionGen.get() || cancel.isCancelled()) return;

                cleanupAudioAndSession();
                emitState(ST_DONE, "Готово", qText, aText);
                finishServiceLater(gen, 1100L);
            } catch (Exception e) {
                if (gen != sessionGen.get() || cancel.isCancelled()) return;
                String msg = e.getMessage();
                if (msg == null || msg.trim().isEmpty()) msg = "Нет ответа от сервера";
                failTurn(gen, msg, true);
            }
        });
    }

    private void startPreview(final String voice, final String sysVoice, final float speed) {
        cancelRunningWork(false);
        final int gen = sessionGen.incrementAndGet();
        final PlannerApiClient.CancelFlag cancel = new PlannerApiClient.CancelFlag();
        activeCancel = cancel;
        beginForegroundSafe("Проверка голоса...", false);
        worker.execute(() -> {
            if (gen != sessionGen.get() || cancel.isCancelled()) return;
            audioRouter.requestFocusForSession();
            interruptSession.activate(() -> handleInterrupt(true));
            PlannerApiClient.Config cfg = prefs.toApiConfig();
            PlannerApiClient api = prefs.hasBearerKey() ? new PlannerApiClient(cfg) : null;
            String sample = "Привет! Я на связи. Нажми два раза по наушнику, чтобы спросить про дела, и один раз, чтобы остановить ответ.";
            speechPlayer.speakReply(sample, api, cfg.mode, voice, sysVoice, speed, cancel);
            if (gen == sessionGen.get()) {
                cleanupAudioAndSession();
                finishServiceLater(gen, 200L);
            }
        });
    }

    private void handleInterrupt(boolean playCue) {
        final int stopGen = sessionGen.incrementAndGet();
        cancelRunningWork(playCue);
        emitState(ST_IDLE, "Остановлено", "", "");
        mainHandler.post(() -> {
            if (stopGen == sessionGen.get()) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        });
    }

    private void cancelRunningWork(boolean playStopCue) {
        PlannerApiClient.CancelFlag cf = activeCancel;
        activeCancel = null;
        if (cf != null) cf.cancel();
        AtomicBoolean rs = activeRecStop;
        activeRecStop = null;
        if (rs != null) rs.set(true);
        speechPlayer.stopNow();
        mainHandler.post(this::destroyRecognizerOnMain);
        if (playStopCue) {
            audioRouter.playCueStopped();
        }
        cleanupAudioAndSession();
    }

    private void cleanupAudioAndSession() {
        interruptSession.deactivate();
        audioRouter.releaseBluetoothMicToStereo(-1, 0L);
        audioRouter.abandonFocus();
        releaseTurnWakeLock();
    }

    private void failTurn(final int gen, final String errorMsg) {
        failTurn(gen, errorMsg, false);
    }

    private void failTurn(final int gen, final String errorMsg, final boolean speakNotice) {
        if (gen != sessionGen.get()) return;
        emitState(ST_ERROR, errorMsg, lastPartial, "");
        if (speakNotice) {
            worker.execute(() -> {
                if (gen != sessionGen.get()) return;
                audioRouter.releaseBluetoothMicToStereo(gen, 120L);
                speechPlayer.speakShortNotice(errorMsg, prefs.getSystemVoiceName(), prefs.getSpeechSpeed());
                if (gen == sessionGen.get()) {
                    cleanupAudioAndSession();
                    finishServiceLater(gen, 400L);
                }
            });
            return;
        }
        audioRouter.playCueStopped();
        cleanupAudioAndSession();
        finishServiceLater(gen, 1400L);
    }

    private void finishServiceLater(final int gen, long delayMs) {
        mainHandler.postDelayed(() -> {
            if (gen == sessionGen.get()) {
                currentState = ST_IDLE;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }, delayMs);
    }

    private void destroyRecognizerOnMain() {
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) {}
            try { recognizer.destroy(); } catch (Exception ignored) {}
            recognizer = null;
        }
    }

    private ComponentName findExternalRecognitionService() {
        try {
            PackageManager pm = getPackageManager();
            List<ResolveInfo> list = pm.queryIntentServices(new Intent(RecognitionService.SERVICE_INTERFACE), 0);
            ComponentName best = null;
            int bestRank = 999;
            for (ResolveInfo ri : list) {
                if (ri == null || ri.serviceInfo == null) continue;
                String pkg = ri.serviceInfo.packageName;
                if (getPackageName().equals(pkg)) continue;
                int rank = 50;
                if ("com.google.android.tts".equals(pkg)) rank = 1;
                else if ("com.google.android.as".equals(pkg)) rank = 2;
                else if ("com.google.android.googlequicksearchbox".equals(pkg)) rank = 3;
                else if (pkg.startsWith("ru.yandex")) rank = 4;
                if (rank < bestRank) {
                    bestRank = rank;
                    best = new ComponentName(pkg, ri.serviceInfo.name);
                }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstMatch(Bundle b) {
        if (b == null) return "";
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty()) return "";
        String s = list.get(0);
        return s == null ? "" : s.trim();
    }

    private void emitState(String state, String message, String q, String a) {
        currentState = state;
        currentMessage = message == null ? "" : message;
        currentQuestion = q == null ? "" : q;
        currentAnswer = a == null ? "" : a;
        Intent i = new Intent(ACTION_STATE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, state);
        i.putExtra(EXTRA_MESSAGE, currentMessage);
        i.putExtra(EXTRA_QUESTION, currentQuestion);
        i.putExtra(EXTRA_ANSWER, currentAnswer);
        sendBroadcast(i);
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Голосовой ассистент", NotificationManager.IMPORTANCE_LOW);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent stopI = new Intent(this, VoiceSessionService.class);
        stopI.setAction(ACTION_INTERRUPT);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPi = PendingIntent.getService(this, 1002, stopI, flags);

        Intent openI = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 1003, openI, flags);

        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Hermes Voice")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Остановить", stopPi).build())
            .build();
    }
}
