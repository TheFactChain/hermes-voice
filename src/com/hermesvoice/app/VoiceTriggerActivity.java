package com.hermesvoice.app;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Lightweight translucent overlay triggered by 3 taps on OnePlus Buds 3 or ASSIST gesture. */
public final class VoiceTriggerActivity extends Activity {
    public static final String EXTRA_ALREADY_STARTED = "already_started";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView badgeView;
    private TextView questionView;
    private TextView answerView;
    private Button primaryBtn;
    private Button secondaryBtn;
    private String lastState = VoiceSessionService.ST_CONNECTING;
    private boolean receiverRegistered;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String st = intent.getStringExtra(VoiceSessionService.EXTRA_STATE);
            String msg = intent.getStringExtra(VoiceSessionService.EXTRA_MESSAGE);
            String q = intent.getStringExtra(VoiceSessionService.EXTRA_QUESTION);
            String a = intent.getStringExtra(VoiceSessionService.EXTRA_ANSWER);
            updateUi(st, msg, q, a);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        buildOverlayUi();
        registerStateReceiver();
        if (getIntent() == null || !getIntent().getBooleanExtra(EXTRA_ALREADY_STARTED, false)) {
            VoiceSessionService.startVoice(this);
        } else {
            String[] snap = VoiceSessionService.getCurrentStateSnapshot();
            if (snap != null && !VoiceSessionService.ST_IDLE.equals(snap[0])) {
                updateUi(snap[0], snap[1], snap[2], snap[3]);
            }
        }
    }

    @Override
    public void onBackPressed() {
        boolean cancelTurn = VoiceSessionService.ST_CONNECTING.equals(lastState)
            || VoiceSessionService.ST_LISTENING.equals(lastState);
        finishOverlay(cancelTurn);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null || !intent.getBooleanExtra(EXTRA_ALREADY_STARTED, false)) {
            VoiceSessionService.startVoice(this);
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    private void registerStateReceiver() {
        IntentFilter f = new IntentFilter(VoiceSessionService.ACTION_STATE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
        receiverRegistered = true;
    }

    private void buildOverlayUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#88000000"));
        root.setOnClickListener(v -> {
            boolean cancelTurn = VoiceSessionService.ST_CONNECTING.equals(lastState)
                || VoiceSessionService.ST_LISTENING.equals(lastState);
            finishOverlay(cancelTurn);
        });

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        int pad = dp(20);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#181B24"));
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), Color.parseColor("#2E3548"));
        card.setBackground(bg);

        badgeView = new TextView(this);
        badgeView.setText("Подключаю наушники...");
        badgeView.setTextColor(Color.parseColor("#7DD3FC"));
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        badgeView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(badgeView);

        questionView = new TextView(this);
        questionView.setTextColor(Color.parseColor("#E5E7EB"));
        questionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        questionView.setPadding(0, dp(10), 0, 0);
        questionView.setVisibility(View.GONE);
        card.addView(questionView);

        ScrollView ansScroll = new ScrollView(this);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        scLp.topMargin = dp(8);
        ansScroll.setLayoutParams(scLp);
        answerView = new TextView(this);
        answerView.setTextColor(Color.parseColor("#CBD5E1"));
        answerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        answerView.setMaxLines(9);
        answerView.setVisibility(View.GONE);
        ansScroll.addView(answerView);
        card.addView(ansScroll);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        actLp.topMargin = dp(16);
        actions.setLayoutParams(actLp);

        primaryBtn = makeButton("Готово", "#10B981");
        primaryBtn.setVisibility(View.GONE);
        primaryBtn.setOnClickListener(v -> VoiceSessionService.finishListeningNow());
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1Lp.rightMargin = dp(8);
        actions.addView(primaryBtn, b1Lp);

        secondaryBtn = makeButton("Отмена", "#DC2626");
        secondaryBtn.setOnClickListener(v -> finishOverlay(true));
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(secondaryBtn, b2Lp);
        card.addView(actions);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        );
        int m = dp(14);
        cardLp.setMargins(m, m, m, dp(24));
        root.addView(card, cardLp);
        setContentView(root);
    }

    private void updateUi(String st, String msg, String q, String a) {
        handler.removeCallbacksAndMessages(null);
        if (st != null) lastState = st;
        if (msg != null && !msg.isEmpty()) badgeView.setText(msg);

        if (VoiceSessionService.ST_LISTENING.equals(st)) {
            badgeView.setTextColor(Color.parseColor("#34D399"));
            primaryBtn.setVisibility(View.VISIBLE);
            secondaryBtn.setText("Отмена");
        } else if (VoiceSessionService.ST_THINKING.equals(st)) {
            badgeView.setTextColor(Color.parseColor("#FBBF24"));
            primaryBtn.setVisibility(View.GONE);
            secondaryBtn.setText("Остановить");
        } else if (VoiceSessionService.ST_SPEAKING.equals(st)) {
            badgeView.setTextColor(Color.parseColor("#60A5FA"));
            primaryBtn.setVisibility(View.GONE);
            secondaryBtn.setText("Остановить");
        } else if (VoiceSessionService.ST_ERROR.equals(st)) {
            badgeView.setTextColor(Color.parseColor("#F87171"));
            primaryBtn.setVisibility(View.GONE);
            secondaryBtn.setText("Закрыть");
        } else {
            badgeView.setTextColor(Color.parseColor("#7DD3FC"));
            primaryBtn.setVisibility(View.GONE);
            secondaryBtn.setText("Отмена");
        }

        if (q != null && !q.isEmpty()) {
            questionView.setText("Ты: " + q);
            questionView.setVisibility(View.VISIBLE);
        }
        if (a != null && !a.isEmpty()) {
            answerView.setText(a);
            answerView.setVisibility(View.VISIBLE);
        }

        if (VoiceSessionService.ST_IDLE.equals(st)) {
            finish();
        } else if (VoiceSessionService.ST_DONE.equals(st)) {
            handler.postDelayed(this::finish, 1100L);
        } else if (VoiceSessionService.ST_ERROR.equals(st)) {
            handler.postDelayed(this::finish, 1700L);
        }
    }

    private void finishOverlay(boolean stopVoice) {
        if (stopVoice) {
            VoiceSessionService.interrupt(this);
        }
        finish();
    }

    private Button makeButton(String title, String hexColor) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(hexColor));
        gd.setCornerRadius(dp(12));
        b.setBackground(gd);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
