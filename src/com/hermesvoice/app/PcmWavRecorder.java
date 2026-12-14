package com.hermesvoice.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Simple 16 kHz 16-bit mono WAV recorder with RMS silence auto-stop.
 * Used as fallback if Android SpeechRecognizer fails over Bluetooth SCO.
 */
public final class PcmWavRecorder {
    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_RECORD_MS = 20000;
    private static final int START_SILENCE_TIMEOUT_MS = 4500;
    private static final int END_SILENCE_MS = 1400;
    private static final double SPEECH_RMS_THRESHOLD = 420.0;

    public interface LevelCallback {
        void onLevel(double rms);
    }

    public static byte[] recordUntilSilence(AtomicBoolean stopSignal, LevelCallback cb) {
        int minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) minBuf = 3200;
        int bufSize = Math.max(minBuf * 2, 6400);
        AudioRecord rec = null;
        try {
            rec = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            );
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                return null;
            }
            ByteArrayOutputStream pcm = new ByteArrayOutputStream(SAMPLE_RATE * 2 * 6);
            byte[] buf = new byte[1600]; // 50ms chunks at 16kHz 16-bit mono
            rec.startRecording();

            long startMs = System.currentTimeMillis();
            long speechStartMs = 0L;
            long lastVoiceMs = startMs;
            boolean heardSpeech = false;
            double noiseFloor = 220.0;
            int noiseSamples = 0;

            while (!stopSignal.get()) {
                int read = rec.read(buf, 0, buf.length);
                if (read < 0) break;
                long now = System.currentTimeMillis();
                if (read > 0) {
                    pcm.write(buf, 0, read);
                    double rms = computeRms(buf, read);
                    if (cb != null) cb.onLevel(rms);
                    // Calibrate ambient noise floor over the first ~300 ms
                    if (!heardSpeech && noiseSamples < 6) {
                        noiseFloor = (noiseFloor * noiseSamples + rms) / (noiseSamples + 1);
                        noiseSamples++;
                    }
                    double thresh = Math.max(SPEECH_RMS_THRESHOLD, Math.min(1800.0, noiseFloor * 2.2));
                    if (rms >= thresh) {
                        if (!heardSpeech) {
                            heardSpeech = true;
                            speechStartMs = now;
                        }
                        lastVoiceMs = now;
                    }
                }
                if (now - startMs >= MAX_RECORD_MS) break;
                if (!heardSpeech && (now - startMs >= START_SILENCE_TIMEOUT_MS)) break;
                if (heardSpeech && (now - speechStartMs >= 600L) && (now - lastVoiceMs >= END_SILENCE_MS)) break;
            }
            try { rec.stop(); } catch (Exception ignored) {}
            if ((!heardSpeech && !stopSignal.get()) || pcm.size() < 3200) return null;
            return wrapWav(pcm.toByteArray(), SAMPLE_RATE, 1, 16);
        } catch (Exception e) {
            return null;
        } finally {
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) {}
            }
        }
    }

    private static double computeRms(byte[] buf, int len) {
        long sum = 0L;
        int samples = len / 2;
        if (samples <= 0) return 0.0;
        for (int i = 0; i + 1 < len; i += 2) {
            short s = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
            sum += (long) s * (long) s;
        }
        return Math.sqrt((double) sum / samples);
    }

    private static byte[] wrapWav(byte[] pcm, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        int dataLen = pcm.length;
        int chunkSize = 36 + dataLen;
        byte[] out = new byte[44 + dataLen];
        out[0] = 'R'; out[1] = 'I'; out[2] = 'F'; out[3] = 'F';
        putIntLE(out, 4, chunkSize);
        out[8] = 'W'; out[9] = 'A'; out[10] = 'V'; out[11] = 'E';
        out[12] = 'f'; out[13] = 'm'; out[14] = 't'; out[15] = ' ';
        putIntLE(out, 16, 16);
        putShortLE(out, 20, 1);
        putShortLE(out, 22, channels);
        putIntLE(out, 24, sampleRate);
        putIntLE(out, 28, byteRate);
        putShortLE(out, 32, blockAlign);
        putShortLE(out, 34, bitsPerSample);
        out[36] = 'd'; out[37] = 'a'; out[38] = 't'; out[39] = 'a';
        putIntLE(out, 40, dataLen);
        System.arraycopy(pcm, 0, out, 44, dataLen);
        return out;
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >> 8) & 0xff);
        b[off + 2] = (byte) ((v >> 16) & 0xff);
        b[off + 3] = (byte) ((v >> 24) & 0xff);
    }

    private static void putShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >> 8) & 0xff);
    }
}
