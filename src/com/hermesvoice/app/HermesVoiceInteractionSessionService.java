package com.hermesvoice.app;

import android.content.Intent;
import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/** Launches our lightweight one-shot overlay when invoked through the Assistant role. */
public final class HermesVoiceInteractionSessionService extends VoiceInteractionSessionService {
    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new VoiceInteractionSession(this) {
            @Override
            public void onPrepareShow(Bundle args, int showFlags) {
                super.onPrepareShow(args, showFlags);
                setUiEnabled(false);
            }

            @Override
            public void onShow(Bundle showArgs, int showFlags) {
                super.onShow(showArgs, showFlags);
                // Start foreground voice session directly under VoiceInteractionSession exemption (works even from pocket/lockscreen).
                VoiceSessionService.startVoice(getContext());
                Intent i = new Intent(getContext(), VoiceTriggerActivity.class);
                i.putExtra(VoiceTriggerActivity.EXTRA_ALREADY_STARTED, true);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                try {
                    startAssistantActivity(i);
                } catch (Exception e) {
                    try { getContext().startActivity(i); } catch (Exception ignored) {}
                }
                hide();
            }
        };
    }
}
