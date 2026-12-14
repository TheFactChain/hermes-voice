package com.hermesvoice.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Active MediaSession that captures 1-tap AVRCP play/pause from OnePlus Buds 3
 * while thinking or speaking so the user can interrupt in under 30 ms,
 * without registering a persistent MediaButtonReceiver that could hijack future Play/Pause.
 */
public final class PlaybackInterruptSession {
    private final Context ctx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaSession session;
    private final AtomicBoolean triggered = new AtomicBoolean(false);

    public PlaybackInterruptSession(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public synchronized void activate(final Runnable onInterrupt) {
        deactivate();
        triggered.set(false);
        session = new MediaSession(ctx, "HermesVoiceInterrupt");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setMediaButtonReceiver(null);

        session.setCallback(new MediaSession.Callback() {
            private void fireOnce() {
                if (triggered.compareAndSet(false, true) && onInterrupt != null) {
                    onInterrupt.run();
                }
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent ke = mediaButtonIntent == null ? null : mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = ke.getKeyCode();
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                        || code == KeyEvent.KEYCODE_MEDIA_STOP
                        || code == KeyEvent.KEYCODE_MEDIA_PLAY
                        || code == KeyEvent.KEYCODE_HEADSETHOOK) {
                        fireOnce();
                        return true;
                    }
                }
                return true;
            }

            @Override public void onPause() { fireOnce(); }
            @Override public void onPlay() { fireOnce(); }
            @Override public void onStop() { fireOnce(); }
        }, mainHandler);

        MediaMetadata meta = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Hermes Voice")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Голосовой ответ")
            .build();
        session.setMetadata(meta);

        PlaybackState state = new PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_PLAY
            )
            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
            .build();
        session.setPlaybackState(state);
        session.setActive(true);
        claimMediaButtonPriority();
    }

    public synchronized void deactivate() {
        if (session != null) {
            try {
                PlaybackState stopped = new PlaybackState.Builder()
                    .setActions(0L)
                    .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                    .build();
                session.setPlaybackState(stopped);
                session.setActive(false);
                session.release();
            } catch (Exception ignored) {}
            session = null;
        }
    }

    /** Plays a 50ms silent USAGE_MEDIA pulse so Android 14 routes AVRCP 1-tap to this MediaSession immediately. */
    private void claimMediaButtonPriority() {
        AudioTrack track = null;
        try {
            int sr = 16000;
            int samples = sr / 20; // 50 ms
            byte[] silence = new byte[samples * 2];
            int minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, silence.length);
            track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bufSize)
                .build();
            track.write(silence, 0, silence.length);
            track.play();
            Thread.sleep(65L);
            track.stop();
        } catch (Exception ignored) {
        } finally {
            if (track != null) {
                try { track.release(); } catch (Exception ignored) {}
            }
        }
    }
}
