package com.hermesvoice.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Manages Bluetooth SCO mic routing, Hi-Fi A2DP stereo restoration, AudioFocus, and soft audio cues. */
public final class AudioRouter {
    private final AudioManager am;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private AudioFocusRequest focusReq;
    private boolean scoActive;
    private int scoOwnerGen = -1;
    private AudioManager.OnCommunicationDeviceChangedListener commListener;

    public AudioRouter(Context ctx) {
        this.am = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    public boolean requestFocusForSession() {
        if (am == null) return false;
        synchronized (lock) {
            abandonFocusLocked();
            AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
            focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {})
                .build();
            int res = am.requestAudioFocus(focusReq);
            return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
    }

    public void abandonFocus() {
        synchronized (lock) {
            abandonFocusLocked();
        }
    }

    private void abandonFocusLocked() {
        if (am != null && focusReq != null) {
            try { am.abandonAudioFocusRequest(focusReq); } catch (Exception ignored) {}
            focusReq = null;
        }
    }

    /** Routes mic to connected Bluetooth headset (SCO / BLE Headset). Returns true if BT mic is active. */
    public boolean routeBluetoothMic(int ownerGen, long settleMs) {
        if (am == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            final AudioDeviceInfo bt = findBluetoothCommDevice();
            if (bt == null) return false;
            final CountDownLatch latch = new CountDownLatch(1);
            boolean alreadyActive = false;
            synchronized (lock) {
                AudioDeviceInfo cur = am.getCommunicationDevice();
                if (cur != null && cur.getId() == bt.getId()) {
                    alreadyActive = true;
                }
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                clearCommListenerLocked();
                if (!alreadyActive) {
                    commListener = device -> {
                        if (device != null && device.getId() == bt.getId()) {
                            latch.countDown();
                        }
                    };
                    try {
                        am.addOnCommunicationDeviceChangedListener(mainHandler::post, commListener);
                    } catch (Exception ignored) {}
                }
                boolean ok = am.setCommunicationDevice(bt);
                if (!ok) {
                    clearCommListenerLocked();
                    am.setMode(AudioManager.MODE_NORMAL);
                    return false;
                }
                scoActive = true;
                scoOwnerGen = ownerGen;
            }
            if (!alreadyActive) {
                try {
                    latch.await(Math.max(200L, settleMs), TimeUnit.MILLISECONDS);
                    Thread.sleep(100L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (lock) {
                return scoActive && scoOwnerGen == ownerGen;
            }
        } else {
            if (!am.isBluetoothScoAvailableOffCall()) return false;
            synchronized (lock) {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
                scoActive = true;
                scoOwnerGen = ownerGen;
            }
            try { Thread.sleep(Math.max(400L, settleMs)); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            synchronized (lock) {
                return scoActive && scoOwnerGen == ownerGen;
            }
        }
    }

    /** Immediately drops HFP/SCO so TTS plays in full Hi-Fi A2DP stereo. Pass ownerGen < 0 to force release. */
    public void releaseBluetoothMicToStereo(int ownerGen, long settleMs) {
        if (am == null) return;
        boolean didRelease = false;
        synchronized (lock) {
            if (!scoActive) return;
            if (ownerGen >= 0 && scoOwnerGen != ownerGen) return;
            scoActive = false;
            scoOwnerGen = -1;
            clearCommListenerLocked();
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    am.clearCommunicationDevice();
                } else {
                    am.setBluetoothScoOn(false);
                    am.stopBluetoothSco();
                }
            } catch (Exception ignored) {}
            try { am.setMode(AudioManager.MODE_NORMAL); } catch (Exception ignored) {}
            didRelease = true;
        }
        if (didRelease && settleMs > 0) {
            try { Thread.sleep(settleMs); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isBluetoothHeadsetConnected() {
        if (am == null) return false;
        if (Build.VERSION.SDK_INT >= 31 && findBluetoothCommDevice() != null) return true;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || (Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                return true;
            }
        }
        return false;
    }

    public void playCueReady() {
        playTone(ToneGenerator.TONE_PROP_BEEP, 48, 95);
    }

    public void playCueAccepted() {
        playTone(ToneGenerator.TONE_PROP_ACK, 42, 85);
    }

    public void playCueStopped() {
        playTone(ToneGenerator.TONE_PROP_NACK, 38, 70);
    }

    private void playTone(int toneType, int vol, int ms) {
        try {
            int stream = scoActive ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC;
            final ToneGenerator tg = new ToneGenerator(stream, vol);
            tg.startTone(toneType, ms);
            mainHandler.postDelayed(() -> {
                try { tg.release(); } catch (Exception ignored) {}
            }, ms + 120L);
        } catch (Exception ignored) {}
    }

    private AudioDeviceInfo findBluetoothCommDevice() {
        if (Build.VERSION.SDK_INT < 31 || am == null) return null;
        List<AudioDeviceInfo> devs = am.getAvailableCommunicationDevices();
        AudioDeviceInfo ble = null;
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return d;
            if (t == AudioDeviceInfo.TYPE_BLE_HEADSET) ble = d;
        }
        return ble;
    }

    private void clearCommListenerLocked() {
        if (Build.VERSION.SDK_INT >= 31 && am != null && commListener != null) {
            try { am.removeOnCommunicationDeviceChangedListener(commListener); } catch (Exception ignored) {}
            commListener = null;
        }
    }
}
