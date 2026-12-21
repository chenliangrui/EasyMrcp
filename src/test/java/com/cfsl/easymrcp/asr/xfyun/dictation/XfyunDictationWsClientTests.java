package com.cfsl.easymrcp.asr.xfyun.dictation;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Request;
import okhttp3.WebSocket;
import okio.ByteString;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XfyunDictationWsClientTests {

    @Test
    void defaultConfigKeepsLegacyBusinessParameters() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client("zh_cn", "mandarin", null, null, null, true, null);
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals("zh_cn", business.get("language").getAsString());
        assertEquals("iat", business.get("domain").getAsString());
        assertEquals("mandarin", business.get("accent").getAsString());
        assertEquals("wpgs", business.get("dwa").getAsString());
        assertFalse(business.has("vad_eos"));
        assertFalse(business.has("ptt"));
        assertFalse(business.has("nunum"));
        assertFalse(business.has("rlang"));
    }

    @Test
    void mandarinWithAllOptionsSendsEveryBusinessParameter() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client("zh_cn", "mandarin", 3000, true, true, true, "zh-hk");
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals("zh_cn", business.get("language").getAsString());
        assertEquals("mandarin", business.get("accent").getAsString());
        assertEquals(3000, business.get("vad_eos").getAsInt());
        assertEquals(1, business.get("ptt").getAsInt());
        assertEquals(1, business.get("nunum").getAsInt());
        assertEquals("wpgs", business.get("dwa").getAsString());
        assertEquals("zh-hk", business.get("rlang").getAsString());
    }

    @Test
    void dialectSkipsDwaAndNunumButKeepsPttAndVadEos() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client("zh_cn", "sichuan", 1500, true, true, true, null);
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals("sichuan", business.get("accent").getAsString());
        assertEquals(1500, business.get("vad_eos").getAsInt());
        assertEquals(1, business.get("ptt").getAsInt());
        assertFalse(business.has("nunum"));
        assertFalse(business.has("dwa"));
        assertFalse(business.has("rlang"));
    }

    @Test
    void englishForcesMandarinAccentAndSkipsChineseOnlyParameters() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client("en_us", "sichuan", 500, true, true, true, "zh-hk");
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals("en_us", business.get("language").getAsString());
        assertEquals("mandarin", business.get("accent").getAsString());
        assertEquals(500, business.get("vad_eos").getAsInt());
        assertFalse(business.has("ptt"));
        assertFalse(business.has("nunum"));
        assertFalse(business.has("dwa"));
        assertFalse(business.has("rlang"));
    }

    @Test
    void disabledBooleansAreSentAsZeroWhenConfigured() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client("zh_cn", "mandarin", null, false, false, false, null);
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals(0, business.get("ptt").getAsInt());
        assertEquals(0, business.get("nunum").getAsInt());
        assertFalse(business.has("dwa"));
    }

    @Test
    void blankLanguageAndAccentFallBackToMandarinDefaults() {
        RecordingWebSocket webSocket = new RecordingWebSocket();
        XfyunDictationWsClient client = client(" ", null, null, null, null, null, null);
        client.webSocket = webSocket;

        client.start();

        JsonObject business = business(webSocket);
        assertEquals("zh_cn", business.get("language").getAsString());
        assertEquals("mandarin", business.get("accent").getAsString());
        assertFalse(business.has("dwa"));
    }

    private XfyunDictationWsClient client(String language, String accent, Integer vadEos,
                                          Boolean ptt, Boolean nunum, Boolean dwa, String rlang) {
        XfyunDictationWsClient client = new XfyunDictationWsClient(
                (action, message, audioDurationMs, speaker) -> {
                }, false, new CountDownLatch(1), new AtomicBoolean(false), "call-123", new AtomicBoolean(false));
        client.setLanguage(language);
        client.setAccent(accent);
        client.setVadEos(vadEos);
        client.setPtt(ptt);
        client.setNunum(nunum);
        client.setDwa(dwa);
        client.setRlang(rlang);
        return client;
    }

    private JsonObject business(RecordingWebSocket webSocket) {
        assertEquals(1, webSocket.textMessages.size());
        return JsonParser.parseString(webSocket.textMessages.get(0))
                .getAsJsonObject()
                .getAsJsonObject("business");
    }

    private static final class RecordingWebSocket implements WebSocket {
        private final List<String> textMessages = new ArrayList<>();

        @Override
        public Request request() {
            return new Request.Builder().url("http://localhost/ws").build();
        }

        @Override
        public long queueSize() {
            return 0;
        }

        @Override
        public boolean send(String text) {
            textMessages.add(text);
            return true;
        }

        @Override
        public boolean send(ByteString bytes) {
            return true;
        }

        @Override
        public boolean close(int code, String reason) {
            return true;
        }

        @Override
        public void cancel() {
        }
    }
}
