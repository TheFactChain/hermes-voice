package com.hermesvoice.app;

import android.content.Intent;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

/** Minimal RecognitionService stub required by Android 14 to qualify for android.app.role.ASSISTANT. */
public final class StubRecognitionService extends RecognitionService {
    @Override
    protected void onStartListening(Intent recognizerIntent, Callback listener) {
        try { listener.error(SpeechRecognizer.ERROR_NO_MATCH); } catch (Exception ignored) {}
    }

    @Override
    protected void onCancel(Callback listener) {}

    @Override
    protected void onStopListening(Callback listener) {}
}
