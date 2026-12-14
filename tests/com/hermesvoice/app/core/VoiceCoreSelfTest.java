package com.hermesvoice.app.core;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Pure JVM self-test for TextSpeechUtils, MiniJson, and PlannerApiClient. */
public final class VoiceCoreSelfTest {
    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void testTextCleaningAndChunking() {
        String raw = "<b>Готово!</b> Записал в план: `созвон` и [ссылка](https://example.com) -> в 15:00.\n```py\nx=1\n```\nВстреча в 1.5 ч. и т.д. Всё проверено!";
        String cleaned = TextSpeechUtils.cleanForSpeech(raw);
        assertTrue(!cleaned.contains("<b>"), "strips html");
        assertTrue(!cleaned.contains("```"), "strips code fence");
        assertTrue(!cleaned.contains("https://"), "strips url");
        assertTrue(!cleaned.contains("->"), "strips arrow");
        assertTrue(cleaned.contains("блок кода"), "replaces code block");
        assertTrue(cleaned.contains("Готово!"), "keeps Russian text");
        assertTrue(cleaned.contains("ссылка"), "keeps link label");

        String longRu = "Первое предложение про т.д. и 1.5 часа в 15:00. "
            + "Второе предложение рассказывает о задачах на завтра и подготовке документов. "
            + "Третье предложение подводит итог дня, напоминая про тренировку вечером и оплату счёта.";
        List<String> chunks = TextSpeechUtils.splitIntoChunks(longRu, 80, 140);
        assertTrue(chunks.size() >= 2, "splits long Russian text into multiple chunks");
        assertTrue(chunks.get(0).contains("т.д.") && chunks.get(0).contains("1.5") && chunks.get(0).endsWith("15:00."),
            "keeps abbreviations/decimals intact while splitting cleanly after sentence ending in time");

        assertTrue("+0%".equals(TextSpeechUtils.formatEdgeRate(1.0f)), "rate 1.0 -> +0%");
        assertTrue("+20%".equals(TextSpeechUtils.formatEdgeRate(1.2f)), "rate 1.2 -> +20%");
        assertTrue("-15%".equals(TextSpeechUtils.formatEdgeRate(0.85f)), "rate 0.85 -> -15%");
    }

    private static void testPlannerAndHermesClients() throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.setExecutor(Executors.newCachedThreadPool());
        final AtomicInteger polls = new AtomicInteger(0);

        srv.createContext("/plans/api/health", ex -> sendJson(ex, 200, "{\"ok\":true,\"multi_tenant\":true}"));
        srv.createContext("/plans/api/plans/voice-check", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if ("Bearer hv_888002_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".equals(auth)) {
                sendJson(ex, 200, "{\"ok\":true,\"user_id\":888002,\"display_name\":\"Ксюша\"}");
                return;
            }
            String uid = ex.getRequestHeaders().getFirst("X-Plans-User-Id");
            if (!"Bearer sec123".equals(auth)) { sendJson(ex, 401, "{\"error\":\"no\"}"); return; }
            if (!"777001".equals(uid)) { sendJson(ex, 404, "{\"error\":\"uid\"}"); return; }
            sendJson(ex, 200, "{\"ok\":true,\"user_id\":777001,\"display_name\":\"\"}");
        });
        srv.createContext("/plans/api/plans/voice-turn", ex -> {
            String path = ex.getRequestURI().getPath();
            if ("POST".equals(ex.getRequestMethod())) {
                String body = readStr(ex.getRequestBody());
                assertTrue(body.contains("Привет"), "POST body contains Russian text");
                sendJson(ex, 200, "{\"ok\":true,\"turn_id\":\"trn_99\",\"text\":\"Привет\",\"status\":\"pending\"}");
                return;
            }
            if (path.endsWith("/trn_99")) {
                int p = polls.incrementAndGet();
                if (p == 1) {
                    sendJson(ex, 200, "{\"ok\":true,\"turn_id\":\"trn_99\",\"status\":\"pending\"}");
                } else {
                    sendJson(ex, 200, "{\"ok\":true,\"turn_id\":\"trn_99\",\"status\":\"done\",\"reply\":\"Добавил задачу на завтра.\",\"ops_count\":1}");
                }
                return;
            }
            sendJson(ex, 404, "{}");
        });
        srv.createContext("/plans/api/plans/tts", ex -> {
            byte[] mp3 = new byte[256];
            mp3[0] = (byte) 0xff; mp3[1] = (byte) 0xf3;
            ex.getResponseHeaders().set("Content-Type", "audio/mpeg");
            ex.getResponseHeaders().set("X-TTS-Engine", "edge:ru-RU-DmitryNeural");
            ex.sendResponseHeaders(200, mp3.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(mp3); }
        });
        srv.createContext("/hermes/v1/models", ex -> sendJson(ex, 200, "{\"data\":[]}"));
        srv.createContext("/hermes/v1/responses", ex -> sendJson(ex, 200,
            "{\"id\":\"resp_42\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Привет из Гермеса!\"}]}]}"));

        srv.start();
        try {
            int port = srv.getAddress().getPort();
            PlannerApiClient planner = new PlannerApiClient(
                new PlannerApiClient.Config(PlannerApiClient.MODE_PLANNER, "http://127.0.0.1:" + port + "/plans", "sec123", "777001")
            );
            assertTrue(planner.checkConnection().contains("планером"), "planner checkConnection");
            PlannerApiClient scoped = new PlannerApiClient(
                new PlannerApiClient.Config(PlannerApiClient.MODE_PLANNER, "http://127.0.0.1:" + port + "/plans", "hv_888002_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "")
            );
            assertTrue(scoped.checkConnection().contains("Ксюша"), "scoped token checkConnection without userId");
            PlannerApiClient.TurnResult tr = planner.sendTextTurn("Привет", false, "", new PlannerApiClient.CancelFlag());
            assertTrue("Добавил задачу на завтра.".equals(tr.reply), "planner reply matched");
            assertTrue(tr.opsCount == 1, "planner opsCount=1");
            assertTrue(polls.get() == 2, "polled until done");

            PlannerApiClient.TtsResult tts = planner.fetchTtsMp3("Тест", "dmitry", "+0%", new PlannerApiClient.CancelFlag());
            assertTrue(tts.mp3Bytes.length == 256, "tts bytes len");
            assertTrue("edge:ru-RU-DmitryNeural".equals(tts.engine), "tts engine header");

            PlannerApiClient hermes = new PlannerApiClient(
                new PlannerApiClient.Config(PlannerApiClient.MODE_HERMES, "http://127.0.0.1:" + port + "/hermes", "hk123", "")
            );
            assertTrue(hermes.checkConnection().contains("Hermes"), "hermes checkConnection");
            PlannerApiClient.TurnResult hr = hermes.sendTextTurn("Как дела?", false, "", new PlannerApiClient.CancelFlag());
            assertTrue("Привет из Гермеса!".equals(hr.reply), "hermes output parsed");
            assertTrue("resp_42".equals(hr.responseId), "hermes responseId parsed");

            // Cancellation check
            PlannerApiClient.CancelFlag cf = new PlannerApiClient.CancelFlag();
            cf.cancel();
            boolean threw = false;
            try {
                planner.fetchTtsMp3("Отмена", "dmitry", "+0%", cf);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue(threw, "cancelled request throws IOException immediately");
        } finally {
            srv.stop(0);
        }
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static String readStr(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) >= 0) if (n > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        testTextCleaningAndChunking();
        testPlannerAndHermesClients();
        System.out.println("VOICE_CORE_SELF_TEST_OK");
    }
}
