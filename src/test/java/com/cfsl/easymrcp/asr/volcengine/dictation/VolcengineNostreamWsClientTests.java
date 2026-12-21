package com.cfsl.easymrcp.asr.volcengine.dictation;

import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
class VolcengineNostreamWsClientTests {

    @Test
    void buildSessionPayload_shouldUseCallEffectiveOptions() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setLanguage("zh-CN");
        config.setEnablePunc(false);
        config.setEnableItn(false);
        config.setEnableDdc(false);
        config.setShowUtterances(false);
        config.setKeywords("旧热词");

        VolcengineNostreamWsClient client = new VolcengineNostreamWsClient(
                config, "call-1", (action, msg, durationMs, speaker) -> {
                }, false, new CountDownLatch(1),
                "新热词", "en-US", true, true, true, true,
                true, 1200, null, null);

        JsonObject payload = ReflectionTestUtils.invokeMethod(client, "buildSessionPayload");

        assertEquals("en-US", payload.getAsJsonObject("audio").get("language").getAsString());
        JsonObject request = payload.getAsJsonObject("request");
        assertTrue(request.get("enable_itn").getAsBoolean());
        assertTrue(request.get("enable_punc").getAsBoolean());
        assertTrue(request.get("enable_ddc").getAsBoolean());
        assertTrue(request.get("show_utterances").getAsBoolean());
        assertTrue(request.get("enable_speaker_info").getAsBoolean());
        assertEquals(1200, request.get("end_window_size").getAsInt());
        assertTrue(request.getAsJsonObject("corpus").get("context").getAsString().contains("新热词"));

        // 单通参数只存在于本次客户端，不修改 Spring 单例配置
        assertEquals("zh-CN", config.getLanguage());
        assertFalse(config.getEnablePunc());
    }

    @Test
    void buildSessionPayload_shouldFallbackToConfigWhenCallOptionsMissing() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setLanguage("zh-CN");
        config.setEnablePunc(true);
        config.setEnableItn(true);
        config.setEnableDdc(false);
        config.setShowUtterances(true);
        config.setKeywords("配置热词");
        config.setSilenceDurationMs(800);

        VolcengineNostreamWsClient client = new VolcengineNostreamWsClient(
                config, "call-1", (action, msg, durationMs, speaker) -> {
                }, false, new CountDownLatch(1),
                "配置热词", null, null, null, null, null,
                null, null, null, null);

        JsonObject payload = ReflectionTestUtils.invokeMethod(client, "buildSessionPayload");

        assertEquals("zh-CN", payload.getAsJsonObject("audio").get("language").getAsString());
        JsonObject request = payload.getAsJsonObject("request");
        assertTrue(request.get("enable_itn").getAsBoolean());
        assertTrue(request.get("enable_punc").getAsBoolean());
        assertFalse(request.get("enable_ddc").getAsBoolean());
        assertTrue(request.get("show_utterances").getAsBoolean());
        assertEquals(800, request.get("end_window_size").getAsInt());
        assertFalse(request.has("enable_speaker_info"));
        assertTrue(request.getAsJsonObject("corpus").get("context").getAsString().contains("配置热词"));
    }

    @Test
    void speakerDiarizationShouldForceShowUtterances() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setEnableSpeakerInfo(false);
        config.setShowUtterances(false);

        VolcengineNostreamWsClient client = new VolcengineNostreamWsClient(
                config, "call-1", (action, msg, durationMs, speaker) -> {
                }, false, new CountDownLatch(1),
                null, null, null, null, null, false,
                true, 800, null, null);

        JsonObject payload = ReflectionTestUtils.invokeMethod(client, "buildSessionPayload");

        JsonObject request = payload.getAsJsonObject("request");
        assertTrue(request.get("enable_speaker_info").getAsBoolean());
        assertTrue(request.get("show_utterances").getAsBoolean());
    }
}
