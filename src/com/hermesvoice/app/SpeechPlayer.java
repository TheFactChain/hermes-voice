package com.hermesvoice.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import com.hermesvoice.app.core.PlannerApiClient;
import com.hermesvoice.app.core.TextSpeechUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plays Russian replies over Hi-Fi A2DP via VPS Edge-TTS / RHVoice MP3 chunks with next-chunk prefetch,
 * automatically falling back to Android system Russian TTS if server TTS is unavailable.
 */
public final class SpeechPlayer {
    public static final String VOICE_SYSTEM = "system";

    private final Context ctx;
    private final ExecutorService prefetchPool = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private MediaPlayer activeMp;
    private TextToSpeech tts;
    private volatile boolean ttsReady;
    private String cachedVoiceName;
    private Voice cachedVoiceObj;
    private final CountDownLatch ttsInitLatch = new CountDownLatch(1);
    private CountDownLatch activePlayLatch;

    public SpeechPlayer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        initTts();
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(ctx, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    tts.setLanguage(new Locale("ru", "RU"));
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                    ttsReady = true;
                }
                ttsInitLatch.countDown();
            });
        } catch (Exception e) {
            ttsInitLatch.countDown();
        }
    }

    public List<String> listRussianSystemVoices() {
        awaitTtsInit();
        List<String> out = new ArrayList<String>();
        synchronized (lock) {
            if (!ttsReady || tts == null) return out;
            try {
                Set<Voice> voices = tts.getVoices();
                if (voices != null) {
                    for (Voice v : voices) {
                        if (v == null || v.getLocale() == null) continue;
                        if ("ru".equalsIgnoreCase(v.getLocale().getLanguage()) && !v.isNetworkConnectionRequired()) {
                            out.add(v.getName());
                        }
                    }
                    if (out.isEmpty()) {
                        for (Voice v : voices) {
                            if (v != null && v.getLocale() != null && "ru".equalsIgnoreCase(v.getLocale().getLanguage())) {
                                out.add(v.getName());
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        Collections.sort(out, Comparator.naturalOrder());
        return out;
    }

    /** Speaks the full reply chunk-by-chunk until finished or interrupted. Returns the engine used. */
    public String speakReply(
        String rawText,
        PlannerApiClient api,
        String mode,
        String voice,
        String sysVoiceName,
        float speed,
        PlannerApiClient.CancelFlag cancel
    ) {
        stopped.set(false);
        String cleaned = TextSpeechUtils.cleanForSpeech(rawText);
        if (cleaned.isEmpty()) return "empty";

        boolean useServer = PlannerApiClient.MODE_PLANNER.equals(mode) && !VOICE_SYSTEM.equals(voice) && api != null;
        String edgeRate = TextSpeechUtils.formatEdgeRate(speed);
        String lastEngine = useServer ? ("server:" + voice) : "android-tts";

        if (!useServer) {
            List<String> localChunks = TextSpeechUtils.splitIntoChunks(cleaned, 420, 420);
            for (String chunk : localChunks) {
                if (isCancelled(cancel)) break;
                speakWithAndroidTts(chunk, sysVoiceName, speed, cancel);
            }
            return "android-tts";
        }

        List<String> chunks = TextSpeechUtils.splitIntoChunks(cleaned, 155, 310);
        if (chunks.isEmpty()) return "empty";

        Future<PlannerApiClient.TtsResult> nextFetch = prefetchPool.submit(
            () -> api.fetchTtsMp3(chunks.get(0), voice, edgeRate, cancel)
        );
        for (int i = 0; i < chunks.size(); i++) {
            if (isCancelled(cancel)) {
                nextFetch.cancel(true);
                break;
            }
            PlannerApiClient.TtsResult fetched = null;
            try {
                fetched = nextFetch.get(22L, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                fetched = null;
            }
            // Start prefetching chunk i+1 while chunk i plays!
            if (i + 1 < chunks.size() && !isCancelled(cancel)) {
                final String nextText = chunks.get(i + 1);
                nextFetch = prefetchPool.submit(() -> api.fetchTtsMp3(nextText, voice, edgeRate, cancel));
            }
            if (isCancelled(cancel)) break;
            if (fetched != null && fetched.mp3Bytes != null && fetched.mp3Bytes.length >= 128) {
                if (!fetched.engine.isEmpty()) lastEngine = fetched.engine;
                boolean played = playMp3Blocking(fetched.mp3Bytes, cancel);
                if (!played && !isCancelled(cancel)) {
                    lastEngine = "android-tts-fallback";
                    speakWithAndroidTts(chunks.get(i), sysVoiceName, speed, cancel);
                }
            } else {
                lastEngine = "android-tts-fallback";
                speakWithAndroidTts(chunks.get(i), sysVoiceName, speed, cancel);
            }
        }
        return lastEngine;
    }

    public void stopNow() {
        stopped.set(true);
        MediaPlayer mp;
        CountDownLatch latch;
        TextToSpeech curTts;
        synchronized (lock) {
            mp = activeMp;
            activeMp = null;
            latch = activePlayLatch;
            curTts = tts;
        }
        // Only stop() here; playMp3Blocking finally block owns mp.release() so there is never a double-release race.
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
        }
        if (curTts != null) {
            try { curTts.stop(); } catch (Exception ignored) {}
        }
        if (latch != null) latch.countDown();
    }

    public void shutdown() {
        stopNow();
        prefetchPool.shutdownNow();
        synchronized (lock) {
            if (tts != null) {
                try { tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
                ttsReady = false;
            }
        }
    }

    private boolean isCancelled(PlannerApiClient.CancelFlag cancel) {
        return stopped.get() || (cancel != null && cancel.isCancelled());
    }

    private boolean playMp3Blocking(byte[] mp3Bytes, PlannerApiClient.CancelFlag cancel) {
        File tmp = null;
        MediaPlayer mp = null;
        CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        try {
            tmp = File.createTempFile("hv_tts_", ".mp3", ctx.getCacheDir());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(mp3Bytes);
            }
            if (isCancelled(cancel)) return false;

            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
            mp.setDataSource(tmp.getAbsolutePath());
            mp.setOnCompletionListener(p -> {
                ok.set(true);
                done.countDown();
            });
            mp.setOnErrorListener((p, what, extra) -> {
                done.countDown();
                return true;
            });
            mp.prepare();
            synchronized (lock) {
                if (isCancelled(cancel)) return false;
                activeMp = mp;
                activePlayLatch = done;
                mp.start();
            }
            done.await(90L, TimeUnit.SECONDS);
            return ok.get();
        } catch (Exception e) {
            return false;
        } finally {
            synchronized (lock) {
                if (activeMp == mp) activeMp = null;
                if (activePlayLatch == done) activePlayLatch = null;
            }
            if (mp != null) {
                try { mp.release(); } catch (Exception ignored) {}
            }
            if (tmp != null) {
                try { tmp.delete(); } catch (Exception ignored) {}
            }
        }
    }

    private void speakWithAndroidTts(String text, String sysVoiceName, float speed, PlannerApiClient.CancelFlag cancel) {
        awaitTtsInit();
        if (isCancelled(cancel)) return;
        final String uttId = "hv_" + UUID.randomUUID().toString();
        final CountDownLatch done = new CountDownLatch(1);
        int res;
        try {
            synchronized (lock) {
                if (!ttsReady || tts == null || isCancelled(cancel)) return;
                tts.setSpeechRate(Math.max(0.75f, Math.min(1.5f, speed)));
                if (sysVoiceName != null && !sysVoiceName.isEmpty()) {
                    if (sysVoiceName.equals(cachedVoiceName) && cachedVoiceObj != null) {
                        tts.setVoice(cachedVoiceObj);
                    } else {
                        Set<Voice> voices = tts.getVoices();
                        if (voices != null) {
                            for (Voice v : voices) {
                                if (v != null && sysVoiceName.equals(v.getName())) {
                                    cachedVoiceName = sysVoiceName;
                                    cachedVoiceObj = v;
                                    tts.setVoice(v);
                                    break;
                                }
                            }
                        }
                    }
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) {}
                    @Override public void onDone(String utteranceId) { if (uttId.equals(utteranceId)) done.countDown(); }
                    @Override public void onError(String utteranceId) { if (uttId.equals(utteranceId)) done.countDown(); }
                    @Override public void onStop(String utteranceId, boolean interrupted) { if (uttId.equals(utteranceId)) done.countDown(); }
                });
                activePlayLatch = done;
                Bundle params = new Bundle();
                params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, android.media.AudioManager.STREAM_MUSIC);
                res = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId);
            }
            if (res == TextToSpeech.SUCCESS) {
                done.await(90L, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
        } finally {
            synchronized (lock) {
                if (activePlayLatch == done) activePlayLatch = null;
            }
        }
    }

    public void speakShortNotice(String text, String sysVoiceName, float speed) {
        if (text == null || text.trim().isEmpty()) return;
        stopped.set(false);
        speakWithAndroidTts(text.trim(), sysVoiceName, speed, null);
    }

    private void awaitTtsInit() {
        try { ttsInitLatch.await(3L, TimeUnit.SECONDS); } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
