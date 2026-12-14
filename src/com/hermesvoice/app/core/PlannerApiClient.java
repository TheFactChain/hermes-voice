package com.hermesvoice.app.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Pure Java HTTPS client for Planner (/api/plans/voice-turn + /api/plans/tts) and Direct Hermes (/v1/responses). */
public final class PlannerApiClient {
    public static final String MODE_PLANNER = "planner";
    public static final String MODE_HERMES = "hermes";

    private static final String HERMES_VOICE_INSTRUCTIONS =
        "Отвечай по-русски, кратко, живо и естественно для озвучки в наушниках: "
        + "1-3 предложения по сути, без markdown, звёздочек, ссылок, списков со спецсимволами и одиночных стрелок.";

    public static final class CancelFlag {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicReference<HttpURLConnection> activeConn = new AtomicReference<HttpURLConnection>(null);

        public boolean isCancelled() { return cancelled.get(); }

        public void cancel() {
            cancelled.set(true);
            HttpURLConnection c = activeConn.getAndSet(null);
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }

        void attach(HttpURLConnection conn) {
            activeConn.set(conn);
            if (cancelled.get()) {
                activeConn.compareAndSet(conn, null);
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }

        void detach(HttpURLConnection conn) {
            activeConn.compareAndSet(conn, null);
        }
    }

    public static final class Config {
        public final String mode;
        public final String baseUrl;
        public final String bearerKey;
        public final String userId;

        public Config(String mode, String baseUrl, String bearerKey, String userId) {
            this.mode = MODE_HERMES.equalsIgnoreCase(mode) ? MODE_HERMES : MODE_PLANNER;
            String u = baseUrl == null ? "" : baseUrl.trim();
            while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
            this.baseUrl = u;
            this.bearerKey = bearerKey == null ? "" : bearerKey.trim();
            this.userId = userId == null ? "" : userId.trim();
        }
    }

    public static final class TurnResult {
        public final String transcript;
        public final String reply;
        public final String responseId;
        public final int opsCount;

        public TurnResult(String transcript, String reply, String responseId, int opsCount) {
            this.transcript = transcript == null ? "" : transcript;
            this.reply = reply == null ? "" : reply;
            this.responseId = responseId == null ? "" : responseId;
            this.opsCount = opsCount;
        }
    }

    public static final class TtsResult {
        public final byte[] mp3Bytes;
        public final String engine;

        public TtsResult(byte[] mp3Bytes, String engine) {
            this.mp3Bytes = mp3Bytes;
            this.engine = engine == null ? "" : engine;
        }
    }

    private final Config cfg;

    public PlannerApiClient(Config cfg) {
        this.cfg = cfg;
    }

    public String checkConnection() throws IOException {
        if (cfg.baseUrl.isEmpty()) throw new IOException("Не указан адрес сервера");
        if (cfg.bearerKey.isEmpty()) throw new IOException("Не указан ключ доступа");
        if (MODE_HERMES.equals(cfg.mode)) {
            HttpResp r = request("GET", cfg.baseUrl + "/v1/models", null, 12000, null);
            if (r.code == 401 || r.code == 403) throw new IOException("Ключ доступа не подошёл (HTTP " + r.code + ")");
            if (r.code != 200) throw new IOException("Сервер ответил ошибкой HTTP " + r.code);
            return "Связь с Hermes установлена";
        }
        HttpResp h = request("GET", cfg.baseUrl + "/api/health", null, 10000, null);
        if (h.code != 200) throw new IOException("Планер недоступен (HTTP " + h.code + ")");
        Map<String, Object> hObj = MiniJson.parseObject(h.bodyText());
        boolean multiTenant = Boolean.TRUE.equals(hObj.get("multi_tenant"));
        boolean isScopedToken = cfg.bearerKey.startsWith("hv_");
        if (multiTenant && !isScopedToken && cfg.userId.isEmpty()) {
            throw new IOException("Укажи ID профиля в планере");
        }
        HttpResp s = request("GET", cfg.baseUrl + "/api/plans/voice-check", null, 12000, null);
        if (s.code == 404 && !isScopedToken) {
            s = request("GET", cfg.baseUrl + "/api/plans/snapshot", null, 12000, null);
        }
        if (s.code == 401 || s.code == 403) throw new IOException("Ключ планера не подошёл (HTTP " + s.code + ")");
        if (s.code == 404) throw new IOException("Профиль пользователя " + cfg.userId + " не найден");
        if (s.code != 200) throw new IOException("Ошибка планера HTTP " + s.code);
        Map<String, Object> sObj = MiniJson.parseObject(s.bodyText());
        String dName = MiniJson.str(sObj, "display_name", "").trim();
        return dName.isEmpty() ? "Связь с планером установлена" : ("Подключено: " + dName);
    }

    public TurnResult sendTextTurn(String text, boolean alsoTelegram, String prevResponseId, CancelFlag cancel) throws IOException {
        if (MODE_HERMES.equals(cfg.mode)) {
            return sendHermesTurn(text, prevResponseId, cancel);
        }
        String payload = MiniJson.object(
            "text", text,
            "also_telegram", Boolean.valueOf(alsoTelegram)
        );
        return submitAndPollPlannerTurn(payload, text, cancel);
    }

    public TurnResult sendAudioTurn(byte[] audioBytes, String ext, boolean alsoTelegram, CancelFlag cancel) throws IOException {
        if (MODE_HERMES.equals(cfg.mode)) {
            throw new IOException("Серверное распознавание речи работает только в режиме планера");
        }
        String b64 = Base64.getEncoder().encodeToString(audioBytes);
        String payload = MiniJson.object(
            "audio_b64", b64,
            "audio_ext", (ext == null || ext.isEmpty()) ? ".wav" : ext,
            "also_telegram", Boolean.valueOf(alsoTelegram)
        );
        return submitAndPollPlannerTurn(payload, "", cancel);
    }

    private TurnResult submitAndPollPlannerTurn(String jsonPayload, String initialText, CancelFlag cancel) throws IOException {
        checkCancelled(cancel);
        HttpResp post = request("POST", cfg.baseUrl + "/api/plans/voice-turn", jsonPayload, 30000, cancel);
        if (post.code == 401 || post.code == 403) throw new IOException("Ошибка авторизации (HTTP " + post.code + ")");
        if (post.code != 200) throw new IOException("Ошибка отправки запроса (HTTP " + post.code + ")");
        Map<String, Object> obj = MiniJson.parseObject(post.bodyText());
        String turnId = MiniJson.str(obj, "turn_id", "").trim();
        String transcript = MiniJson.str(obj, "text", initialText).trim();
        if (turnId.isEmpty()) throw new IOException("Сервер не вернул номер запроса");

        long deadline = System.currentTimeMillis() + 95000L;
        while (System.currentTimeMillis() < deadline) {
            checkCancelled(cancel);
            long t0 = System.currentTimeMillis();
            HttpResp poll = request("GET", cfg.baseUrl + "/api/plans/voice-turn/" + turnId + "?wait=25", null, 35000, cancel);
            if (poll.code != 200) throw new IOException("Ошибка ожидания ответа (HTTP " + poll.code + ")");
            Map<String, Object> pObj = MiniJson.parseObject(poll.bodyText());
            String st = MiniJson.str(pObj, "status", "pending");
            if ("done".equalsIgnoreCase(st)) {
                String reply = MiniJson.str(pObj, "reply", "").trim();
                int opsCount = MiniJson.numInt(pObj, "ops_count", 0);
                return new TurnResult(transcript, reply, "", opsCount);
            }
            if (System.currentTimeMillis() - t0 < 800L) {
                try { Thread.sleep(350L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
        throw new IOException("Планер слишком долго отвечает");
    }

    @SuppressWarnings("unchecked")
    private TurnResult sendHermesTurn(String text, String prevResponseId, CancelFlag cancel) throws IOException {
        checkCancelled(cancel);
        String payload = MiniJson.object(
            "model", "hermes-agent",
            "instructions", HERMES_VOICE_INSTRUCTIONS,
            "input", text,
            "previous_response_id", (prevResponseId != null && !prevResponseId.isEmpty()) ? prevResponseId : null
        );
        HttpResp r = request("POST", cfg.baseUrl + "/v1/responses", payload, 65000, cancel);
        if (r.code == 401 || r.code == 403) throw new IOException("Ошибка авторизации Hermes (HTTP " + r.code + ")");
        if (r.code != 200) throw new IOException("Ошибка Hermes HTTP " + r.code);
        Map<String, Object> obj = MiniJson.parseObject(r.bodyText());
        String respId = MiniJson.str(obj, "id", "");
        String outText = MiniJson.str(obj, "output_text", "").trim();
        if (outText.isEmpty() && obj.get("output") instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object itemObj : (List<Object>) obj.get("output")) {
                if (!(itemObj instanceof Map)) continue;
                Map<String, Object> item = (Map<String, Object>) itemObj;
                if (!(item.get("content") instanceof List)) continue;
                for (Object cObj : (List<Object>) item.get("content")) {
                    if (!(cObj instanceof Map)) continue;
                    Map<String, Object> part = (Map<String, Object>) cObj;
                    String partText = MiniJson.str(part, "text", "").trim();
                    if (!partText.isEmpty()) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(partText);
                    }
                }
            }
            outText = sb.toString().trim();
        }
        if (outText.isEmpty()) outText = "Готово.";
        return new TurnResult(text, outText, respId, 0);
    }

    public TtsResult fetchTtsMp3(String text, String voice, String rate, CancelFlag cancel) throws IOException {
        checkCancelled(cancel);
        if (!MODE_PLANNER.equals(cfg.mode)) {
            throw new IOException("Серверная озвучка доступна в режиме планера");
        }
        String payload = MiniJson.object(
            "text", text,
            "voice", (voice == null || voice.isEmpty()) ? "dmitry" : voice,
            "rate", (rate == null || rate.isEmpty()) ? "+0%" : rate
        );
        HttpResp r = request("POST", cfg.baseUrl + "/api/plans/tts", payload, 25000, cancel);
        if (r.code != 200) throw new IOException("Ошибка озвучки HTTP " + r.code);
        if (r.body == null || r.body.length < 128) throw new IOException("Пустой аудиоответ");
        return new TtsResult(r.body, r.ttsEngine);
    }

    private void checkCancelled(CancelFlag cancel) throws IOException {
        if (cancel != null && cancel.isCancelled()) {
            throw new IOException("Отменено");
        }
    }

    private HttpResp request(String method, String urlStr, String jsonBody, int readTimeoutMs, CancelFlag cancel) throws IOException {
        checkCancelled(cancel);
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (cancel != null) cancel.attach(conn);
        try {
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setUseCaches(false);
            if (!cfg.bearerKey.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + cfg.bearerKey);
            }
            if (!cfg.userId.isEmpty() && MODE_PLANNER.equals(cfg.mode)) {
                conn.setRequestProperty("X-Plans-User-Id", cfg.userId);
            }
            if (jsonBody != null) {
                byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(out.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(out);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            byte[] body = readAll(is);
            String engine = conn.getHeaderField("X-TTS-Engine");
            return new HttpResp(code, body, engine == null ? "" : engine);
        } catch (UnknownHostException e) {
            throw new IOException("Нет интернета");
        } catch (SocketTimeoutException e) {
            throw new IOException("Сервер долго не отвечает");
        } catch (ConnectException | SSLException e) {
            throw new IOException("Не удалось подключиться к серверу");
        } finally {
            if (cancel != null) cancel.detach(conn);
            conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream is) throws IOException {
        if (is == null) return new byte[0];
        final int maxBytes = 16 * 1024 * 1024;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) >= 0) {
            if (n > 0) {
                total += n;
                if (total > maxBytes) throw new IOException("Ответ сервера слишком большой");
                bos.write(buf, 0, n);
            }
        }
        return bos.toByteArray();
    }

    private static final class HttpResp {
        final int code;
        final byte[] body;
        final String ttsEngine;

        HttpResp(int code, byte[] body, String ttsEngine) {
            this.code = code;
            this.body = body;
            this.ttsEngine = ttsEngine;
        }

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }
}
