package com.hermesvoice.app;

import android.os.Bundle;
import android.service.voice.VoiceInteractionService;

/** Qualifies Hermes Voice for the Android 14 Default Digital Assistant role. */
public final class HermesVoiceInteractionService extends VoiceInteractionService {
    @Override
    public void onReady() {
        super.onReady();
    }

    public void triggerVoiceSession() {
        showSession(new Bundle(), 0);
    }
}
