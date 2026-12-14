package com.hermesvoice.app;

import android.Manifest;
import android.app.Activity;
import android.app.role.RoleManager;
import android.content.BroadcastReceiver;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.hermesvoice.app.core.MiniJson;
import com.hermesvoice.app.core.PlannerApiClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Clean Russian settings and voice control screen for Hermes Voice. */
public final class MainActivity extends Activity {
    private static final int REQ_PERMS = 2001;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private SecurePrefs prefs;
    private SpeechPlayer voiceDiscoveryPlayer;

    private TextView roleStatusView;
    private Button roleBtn;
    private Button permBtn;
    private Button mainVoiceBtn;
    private TextView liveStateView;
    private TextView lastDialogueView;

    private LinearLayout voiceBody;
    private TextView voiceToggleTitle;
    private LinearLayout connBody;
    private TextView connToggleTitle;

    private Spinner modeSpinner;
    private EditText urlInput;
    private EditText keyInput;
    private EditText userIdInput;
    private TextView userIdLabel;
    private CheckBox alsoTgCheck;
    private TextView connStatusView;

    private Spinner voiceSpinner;
    private final List<String> voiceLabels = new ArrayList<String>();
    private final List<String> voiceIds = new ArrayList<String>();
    private final List<String> voiceSysNames = new ArrayList<String>();
    private TextView speedLabel;
    private SeekBar speedSeek;
    private Spinner sttSpinner;

    private boolean receiverRegistered;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String st = intent.getStringExtra(VoiceSessionService.EXTRA_STATE);
            String msg = intent.getStringExtra(VoiceSessionService.EXTRA_MESSAGE);
            if (msg != null && !msg.isEmpty() && liveStateView != null) {
                liveStateView.setText(msg);
            }
            updateMainVoiceButton(st);
            refreshLastDialogue();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new SecurePrefs(this);
        buildUi();
        loadSavedValues();
        loadVoicesAsync();
        registerStateReceiver();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRoleAndPermStatus();
        updateMainVoiceButton(VoiceSessionService.getCurrentState());
        refreshLastDialogue();
    }

    @Override
    protected void onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        if (voiceDiscoveryPlayer != null) {
            voiceDiscoveryPlayer.shutdown();
            voiceDiscoveryPlayer = null;
        }
        bg.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0F131A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        root.setPadding(p, dp(24), p, dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Hermes Voice");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("2 тапа по наушнику запускают вопрос. 1 тап останавливает ответ.");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitle);

        // Card 1: Actions & Assistant Role
        LinearLayout topCard = makeCard(root);
        roleStatusView = makeBodyText("Проверяю статус...");
        topCard.addView(roleStatusView);

        LinearLayout roleBtns = makeRow(topCard, dp(10));
        roleBtn = makeButton("Выбрать ассистентом", "#2563EB");
        roleBtn.setOnClickListener(v -> openAssistantSettings());
        addWeighted(roleBtns, roleBtn, 1f, dp(6));

        permBtn = makeButton("Дать разрешения", "#334155");
        permBtn.setOnClickListener(v -> requestNeededPermissions());
        addWeighted(roleBtns, permBtn, 1f, 0);

        mainVoiceBtn = makeButton("Спросить голосом", "#10B981");
        mainVoiceBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mainVoiceBtn.setPadding(dp(16), dp(16), dp(16), dp(16));
        mainVoiceBtn.setOnClickListener(v -> onMainVoiceClicked());
        LinearLayout.LayoutParams mvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        mvLp.topMargin = dp(12);
        topCard.addView(mainVoiceBtn, mvLp);

        liveStateView = makeMutedText("Готов к работе");
        liveStateView.setPadding(0, dp(8), 0, 0);
        topCard.addView(liveStateView);

        // Card 2: Last dialogue
        LinearLayout histCard = makeCard(root);
        histCard.addView(makeSectionTitle("Последний разговор"));
        lastDialogueView = makeBodyText("Пока не было запросов.");
        lastDialogueView.setPadding(0, dp(6), 0, 0);
        histCard.addView(lastDialogueView);

        // Card 3: Collapsible Voice & Speed
        LinearLayout voiceCard = makeCard(root);
        voiceToggleTitle = makeSectionTitle("Голос и скорость (нажми, чтобы открыть)");
        voiceCard.addView(voiceToggleTitle);
        voiceBody = new LinearLayout(this);
        voiceBody.setOrientation(LinearLayout.VERTICAL);
        voiceBody.setVisibility(View.GONE);
        voiceCard.addView(voiceBody);
        voiceToggleTitle.setOnClickListener(v -> toggleSection(voiceBody, voiceToggleTitle, "Голос и скорость"));

        voiceBody.addView(makeFieldLabel("Голос ответа"));
        voiceSpinner = makeSpinner(new String[]{"Телефон (мгновенно): ru-ru-x-ruf-local"});
        voiceBody.addView(voiceSpinner);

        speedLabel = makeFieldLabel("Скорость речи: 1.10x");
        voiceBody.addView(speedLabel);
        speedSeek = new SeekBar(this);
        speedSeek.setMax(12); // 0.80 .. 1.40 step 0.05
        speedSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                float sp = 0.80f + progress * 0.05f;
                speedLabel.setText(String.format(Locale.US, "Скорость речи: %.2fx", sp));
                if (fromUser) prefs.setSpeechSpeed(sp);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        voiceBody.addView(speedSeek);

        Button previewBtn = makeButton("Послушать голос", "#334155");
        previewBtn.setOnClickListener(v -> previewSelectedVoice());
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pvLp.topMargin = dp(10);
        voiceBody.addView(previewBtn, pvLp);

        // Card 4: Collapsible Connection (auto-opened only if not configured yet)
        LinearLayout connCard = makeCard(root);
        boolean configured = prefs.hasBearerKey() && !prefs.getBaseUrl().isEmpty();
        connToggleTitle = makeSectionTitle(configured ? "Подключение: настроено (нажми, чтобы изменить)" : "Подключение (нужно заполнить)");
        connCard.addView(connToggleTitle);
        connBody = new LinearLayout(this);
        connBody.setOrientation(LinearLayout.VERTICAL);
        connBody.setVisibility(configured ? View.GONE : View.VISIBLE);
        connCard.addView(connBody);
        connToggleTitle.setOnClickListener(v -> toggleSection(connBody, connToggleTitle, "Подключение"));

        connBody.addView(makeFieldLabel("Режим работы"));
        modeSpinner = makeSpinner(new String[]{"Мой планер (рекомендуется)", "Прямой Hermes"});
        connBody.addView(modeSpinner);

        connBody.addView(makeFieldLabel("Адрес сервера"));
        urlInput = makeEditText("https://example.com/plans", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        connBody.addView(urlInput);

        connBody.addView(makeFieldLabel("Ключ доступа"));
        keyInput = makeEditText("Введи ключ доступа", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        connBody.addView(keyInput);

        userIdLabel = makeFieldLabel("ID профиля (необязательно для личного ключа)");
        connBody.addView(userIdLabel);
        userIdInput = makeEditText("Оставь пустым, если ключ начинается с hv_", InputType.TYPE_CLASS_NUMBER);
        connBody.addView(userIdInput);

        alsoTgCheck = new CheckBox(this);
        alsoTgCheck.setText("Дублировать голосовые ответы в Telegram");
        alsoTgCheck.setTextColor(Color.parseColor("#E2E8F0"));
        alsoTgCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cbLp.topMargin = dp(8);
        connBody.addView(alsoTgCheck, cbLp);

        connBody.addView(makeFieldLabel("Распознавание речи"));
        sttSpinner = makeSpinner(new String[]{"Авто (телефон, быстро)", "Запись на сервер (запасной)"});
        connBody.addView(sttSpinner);

        LinearLayout connRow1 = makeRow(connBody, dp(12));
        Button saveBtn = makeButton("Сохранить", "#2563EB");
        saveBtn.setOnClickListener(v -> { saveSettings(); refreshRoleAndPermStatus(); toast("Настройки сохранены"); });
        addWeighted(connRow1, saveBtn, 1f, dp(6));

        Button testBtn = makeButton("Проверить связь", "#334155");
        testBtn.setOnClickListener(v -> runConnectionCheck());
        addWeighted(connRow1, testBtn, 1f, 0);

        Button pasteBtn = makeButton("Вставить настройки из буфера", "#1E293B");
        pasteBtn.setOnClickListener(v -> importFromClipboard());
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pLp.topMargin = dp(8);
        connBody.addView(pasteBtn, pLp);

        connStatusView = makeMutedText("");
        connStatusView.setPadding(0, dp(8), 0, 0);
        connBody.addView(connStatusView);

        setContentView(scroll);
    }

    private void loadSavedValues() {
        boolean isHermes = PlannerApiClient.MODE_HERMES.equals(prefs.getMode());
        modeSpinner.setSelection(isHermes ? 1 : 0);
        urlInput.setText(prefs.getBaseUrl());
        userIdInput.setText(prefs.getUserId());
        alsoTgCheck.setChecked(prefs.isAlsoTelegram());
        keyInput.setText("");
        keyInput.setHint(prefs.hasBearerKey() ? "Ключ сохранён (введи новый для замены)" : "Введи ключ доступа");

        float sp = prefs.getSpeechSpeed();
        int prog = Math.max(0, Math.min(12, Math.round((sp - 0.80f) / 0.05f)));
        speedSeek.setProgress(prog);
        speedLabel.setText(String.format(Locale.US, "Скорость речи: %.2fx", sp));

        sttSpinner.setSelection(SecurePrefs.STT_SERVER.equals(prefs.getSttMode()) ? 1 : 0);
        updateModeVisibility(isHermes);

        modeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                updateModeVisibility(pos == 1);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        sttSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.setSttMode(pos == 1 ? SecurePrefs.STT_SERVER : SecurePrefs.STT_AUTO);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void updateModeVisibility(boolean isHermes) {
        int vis = isHermes ? View.GONE : View.VISIBLE;
        userIdLabel.setVisibility(vis);
        userIdInput.setVisibility(vis);
        alsoTgCheck.setVisibility(vis);
    }

    private void saveSettings() {
        boolean isHermes = modeSpinner.getSelectedItemPosition() == 1;
        prefs.setMode(isHermes ? PlannerApiClient.MODE_HERMES : PlannerApiClient.MODE_PLANNER);
        prefs.setBaseUrl(urlInput.getText().toString());
        prefs.setUserId(userIdInput.getText().toString());
        prefs.setAlsoTelegram(alsoTgCheck.isChecked());
        String newKey = keyInput.getText().toString().trim();
        if (!newKey.isEmpty()) {
            try {
                prefs.setBearerKey(newKey);
                keyInput.setText("");
                keyInput.setHint("Ключ сохранён (введи новый для замены)");
            } catch (Exception e) {
                toast("Не удалось сохранить ключ в хранилище");
            }
        }
        int vIdx = voiceSpinner.getSelectedItemPosition();
        if (vIdx >= 0 && vIdx < voiceIds.size()) {
            prefs.setVoice(voiceIds.get(vIdx));
            prefs.setSystemVoiceName(voiceSysNames.get(vIdx));
        }
        prefs.setSttMode(sttSpinner.getSelectedItemPosition() == 1 ? SecurePrefs.STT_SERVER : SecurePrefs.STT_AUTO);
    }

    private void runConnectionCheck() {
        saveSettings();
        connStatusView.setTextColor(Color.parseColor("#94A3B8"));
        connStatusView.setText("Проверяю связь...");
        final PlannerApiClient.Config cfg = prefs.toApiConfig();
        bg.execute(() -> {
            try {
                String okMsg = new PlannerApiClient(cfg).checkConnection();
                runOnUiThread(() -> {
                    connStatusView.setTextColor(Color.parseColor("#34D399"));
                    connStatusView.setText(okMsg);
                });
            } catch (Exception e) {
                final String err = e.getMessage() == null ? "Не удалось подключиться" : e.getMessage();
                runOnUiThread(() -> {
                    connStatusView.setTextColor(Color.parseColor("#F87171"));
                    connStatusView.setText(err);
                });
            }
        });
    }

    private void importFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) {
            toast("Буфер обмена пуст");
            return;
        }
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0 || cd.getItemAt(0).getText() == null) {
            toast("В буфере нет текста");
            return;
        }
        String raw = cd.getItemAt(0).getText().toString().trim();
        if (raw.isEmpty()) {
            toast("Буфер обмена пуст");
            return;
        }
        boolean applied = false;
        if (raw.startsWith("{")) {
            Map<String, Object> m = MiniJson.parseObject(raw);
            String u = MiniJson.str(m, "url", "").trim();
            String k = MiniJson.str(m, "key", "").trim();
            String uid = MiniJson.str(m, "user_id", "").trim();
            String md = MiniJson.str(m, "mode", "").trim();
            if (!md.isEmpty()) {
                boolean h = PlannerApiClient.MODE_HERMES.equalsIgnoreCase(md);
                modeSpinner.setSelection(h ? 1 : 0);
                updateModeVisibility(h);
            }
            if (!u.isEmpty()) { urlInput.setText(u); applied = true; }
            if (!k.isEmpty()) { prefs.setBearerKey(k); keyInput.setText(""); keyInput.setHint("Ключ сохранён (введи новый для замены)"); applied = true; }
            if (!uid.isEmpty()) { userIdInput.setText(uid); applied = true; }
        } else {
            for (String line : raw.split("\\r?\\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim().toLowerCase(Locale.US);
                String v = line.substring(eq + 1).trim();
                if (v.isEmpty()) continue;
                if ("url".equals(k) || "base_url".equals(k)) { urlInput.setText(v); applied = true; }
                else if ("key".equals(k) || "secret".equals(k) || "token".equals(k)) {
                    try {
                        prefs.setBearerKey(v);
                        keyInput.setText("");
                        keyInput.setHint("Ключ сохранён (введи новый для замены)");
                        applied = true;
                    } catch (Exception e) {
                        toast("Не удалось сохранить ключ в хранилище");
                    }
                }
                else if ("user_id".equals(k) || "uid".equals(k)) { userIdInput.setText(v); applied = true; }
            }
        }
        if (applied) {
            saveSettings();
            toast("Настройки вставлены, проверяю связь");
            runConnectionCheck();
        } else {
            toast("Не удалось распознать настройки в буфере");
        }
    }

    private void loadVoicesAsync() {
        voiceDiscoveryPlayer = new SpeechPlayer(this);
        final SpeechPlayer playerRef = voiceDiscoveryPlayer;
        bg.execute(() -> {
            List<String> sysVoices = playerRef.listRussianSystemVoices();
            // Shut down temporary TTS binder immediately to keep RAM/battery footprint at zero.
            playerRef.shutdown();
            if (isFinishing() || isDestroyed()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                voiceLabels.clear();
                voiceIds.clear();
                voiceSysNames.clear();
                if (sysVoices.contains("ru-ru-x-ruf-local")) {
                    addVoiceOpt("Телефон (мгновенно): ru-ru-x-ruf-local", SpeechPlayer.VOICE_SYSTEM, "ru-ru-x-ruf-local");
                }
                for (String sv : sysVoices) {
                    if ("ru-ru-x-ruf-local".equals(sv)) continue;
                    addVoiceOpt("Телефон: " + sv, SpeechPlayer.VOICE_SYSTEM, sv);
                }
                addVoiceOpt("Голос телефона (по умолчанию)", SpeechPlayer.VOICE_SYSTEM, "");
                addVoiceOpt("Дмитрий (нейросеть, сервер)", "dmitry", "");
                addVoiceOpt("Светлана (нейросеть, сервер)", "svetlana", "");
                ArrayAdapter<String> ad = makeSpinnerAdapter(voiceLabels.toArray(new String[0]));
                voiceSpinner.setAdapter(ad);

                String curV = prefs.getVoice();
                String curSv = prefs.getSystemVoiceName();
                int sel = 0;
                for (int i = 0; i < voiceIds.size(); i++) {
                    if (voiceIds.get(i).equals(curV) && voiceSysNames.get(i).equals(curSv)) {
                        sel = i;
                        break;
                    }
                }
                voiceSpinner.setSelection(sel);
                voiceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                    @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                        if (pos >= 0 && pos < voiceIds.size()) {
                            prefs.setVoice(voiceIds.get(pos));
                            prefs.setSystemVoiceName(voiceSysNames.get(pos));
                        }
                    }
                    @Override public void onNothingSelected(AdapterView<?> parent) {}
                });
            });
        });
    }

    private void addVoiceOpt(String label, String id, String sysName) {
        voiceLabels.add(label);
        voiceIds.add(id);
        voiceSysNames.add(sysName);
    }

    private void previewSelectedVoice() {
        saveSettings();
        int idx = voiceSpinner.getSelectedItemPosition();
        String v = (idx >= 0 && idx < voiceIds.size()) ? voiceIds.get(idx) : "dmitry";
        String sv = (idx >= 0 && idx < voiceSysNames.size()) ? voiceSysNames.get(idx) : "";
        VoiceSessionService.previewVoice(this, v, sv, prefs.getSpeechSpeed());
    }

    private void toggleSection(LinearLayout body, TextView header, String title) {
        boolean open = body.getVisibility() != View.VISIBLE;
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        header.setText(open ? (title + " (нажми, чтобы скрыть)") : (title + " (нажми, чтобы открыть)"));
    }

    private void onMainVoiceClicked() {
        String st = VoiceSessionService.getCurrentState();
        if (VoiceSessionService.ST_LISTENING.equals(st)
            || VoiceSessionService.ST_THINKING.equals(st)
            || VoiceSessionService.ST_SPEAKING.equals(st)
            || VoiceSessionService.ST_CONNECTING.equals(st)) {
            VoiceSessionService.interrupt(this);
        } else {
            startActivity(new Intent(this, VoiceTriggerActivity.class));
        }
    }

    private void updateMainVoiceButton(String st) {
        if (mainVoiceBtn == null) return;
        boolean busy = VoiceSessionService.ST_CONNECTING.equals(st)
            || VoiceSessionService.ST_LISTENING.equals(st)
            || VoiceSessionService.ST_THINKING.equals(st)
            || VoiceSessionService.ST_SPEAKING.equals(st);
        mainVoiceBtn.setText(busy ? "Остановить" : "Спросить голосом");
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(busy ? "#DC2626" : "#10B981"));
        gd.setCornerRadius(dp(12));
        mainVoiceBtn.setBackground(gd);
    }

    private void refreshRoleAndPermStatus() {
        boolean isAsst = false;
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager rm = (RoleManager) getSystemService(ROLE_SERVICE);
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                isAsst = rm.isRoleHeld(RoleManager.ROLE_ASSISTANT);
            }
        }
        boolean hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean hasBt = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        boolean hasNotif = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        boolean hasPerms = hasMic && hasBt && hasNotif;
        boolean hasConn = prefs.hasBearerKey() && !prefs.getBaseUrl().isEmpty();

        if (isAsst && hasPerms && hasConn) {
            roleStatusView.setText("Всё готово к работе");
            roleStatusView.setTextColor(Color.parseColor("#34D399"));
        } else {
            StringBuilder sb = new StringBuilder();
            if (!isAsst) sb.append("Выбери Hermes Voice ассистентом по умолчанию. ");
            if (!hasPerms) sb.append("Выдай доступ к микрофону и наушникам. ");
            if (!hasConn) sb.append("Заполни подключение ниже.");
            roleStatusView.setText(sb.toString().trim());
            roleStatusView.setTextColor(Color.parseColor("#FBBF24"));
        }
        roleBtn.setVisibility(isAsst ? View.GONE : View.VISIBLE);
        permBtn.setVisibility(hasPerms ? View.GONE : View.VISIBLE);
    }

    private void refreshLastDialogue() {
        String q = prefs.getLastQuestion();
        String a = prefs.getLastAnswer();
        if (q.isEmpty() && a.isEmpty()) {
            lastDialogueView.setText("Пока не было запросов.");
        } else {
            lastDialogueView.setText("Ты: " + q + "\n\nОтвет: " + a);
        }
    }

    private void openAssistantSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)); } catch (Exception ignored) {}
        }
    }

    private void requestNeededPermissions() {
        List<String> req = new ArrayList<String>();
        req.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 31) req.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) req.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(req.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshRoleAndPermStatus();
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

    private LinearLayout makeCard(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        c.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#181D27"));
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), Color.parseColor("#273043"));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(14);
        parent.addView(c, lp);
        return c;
    }

    private LinearLayout makeRow(LinearLayout parent, int topMargin) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = topMargin;
        parent.addView(row, lp);
        return row;
    }

    private void addWeighted(LinearLayout row, View v, float weight, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = rightMargin;
        row.addView(v, lp);
    }

    private TextView makeSectionTitle(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView makeFieldLabel(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private TextView makeBodyText(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.parseColor("#E2E8F0"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        return tv;
    }

    private TextView makeMutedText(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        return tv;
    }

    private EditText makeEditText(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextColor(Color.WHITE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setInputType(inputType);
        et.setSingleLine(true);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor("#0F131A"));
        gd.setCornerRadius(dp(10));
        gd.setStroke(dp(1), Color.parseColor("#334155"));
        et.setBackground(gd);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private Spinner makeSpinner(String[] items) {
        Spinner sp = new Spinner(this);
        sp.setAdapter(makeSpinnerAdapter(items));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor("#0F131A"));
        gd.setCornerRadius(dp(10));
        gd.setStroke(dp(1), Color.parseColor("#334155"));
        sp.setBackground(gd);
        sp.setPadding(dp(8), dp(6), dp(8), dp(6));
        return sp;
    }

    private ArrayAdapter<String> makeSpinnerAdapter(String[] items) {
        return new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                return tv;
            }
            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(Color.parseColor("#181D27"));
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
    }

    private Button makeButton(String title, String hexColor) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(hexColor));
        gd.setCornerRadius(dp(10));
        b.setBackground(gd);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
