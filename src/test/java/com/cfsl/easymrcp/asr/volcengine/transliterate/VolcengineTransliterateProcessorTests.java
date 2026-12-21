package com.cfsl.easymrcp.asr.volcengine.transliterate;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VolcengineTransliterateProcessorTests {

    @Test
    void parseAsrOptionsShouldKeepExistingThreeKeys() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setEnableSpeakerInfo(true);
        config.setKeywords("配置热词");
        config.setSilenceDurationMs(800);
        VolcengineTransliterateProcessor processor = new VolcengineTransliterateProcessor(config);
        processor.setAsrOptions(JSONObject.parseObject(
                "{\"speakerDiarization\":false,\"hotwordData\":\" 你好 \",\"maxSentenceSilence\":1200}"));

        ReflectionTestUtils.invokeMethod(processor, "parseAsrOptions");

        assertEquals(Boolean.FALSE, ReflectionTestUtils.getField(processor, "enableSpeakerInfo"));
        assertEquals("你好", ReflectionTestUtils.getField(processor, "keywords"));
        assertEquals(1200, ReflectionTestUtils.getField(processor, "silenceDurationMs"));
    }

    @Test
    void parseAsrOptionsShouldApplyPunctuationItnDdcOverrides() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setEnablePunc(true);
        config.setEnableItn(true);
        config.setEnableDdc(true);
        VolcengineTransliterateProcessor processor = new VolcengineTransliterateProcessor(config);
        processor.setAsrOptions(JSONObject.parseObject(
                "{\"volcenginePunctuation\":false,\"volcengineItn\":\"false\",\"volcengineDdc\":true}"));

        ReflectionTestUtils.invokeMethod(processor, "parseAsrOptions");

        assertEquals(Boolean.FALSE, ReflectionTestUtils.getField(processor, "enablePunc"));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.getField(processor, "enableItn"));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(processor, "enableDdc"));
    }

    @Test
    void parseAsrOptionsShouldFallbackOnEmptyOrInvalidValue() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setEnableSpeakerInfo(true);
        config.setKeywords("配置热词");
        config.setSilenceDurationMs(800);
        VolcengineTransliterateProcessor processor = new VolcengineTransliterateProcessor(config);
        processor.setAsrOptions(JSONObject.parseObject(
                "{\"hotwordData\":\"  \",\"volcenginePunctuation\":\"bad\"}"));

        ReflectionTestUtils.invokeMethod(processor, "parseAsrOptions");

        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(processor, "enableSpeakerInfo"));
        assertEquals("配置热词", ReflectionTestUtils.getField(processor, "keywords"));
        assertEquals(800, ReflectionTestUtils.getField(processor, "silenceDurationMs"));
        assertNull(ReflectionTestUtils.getField(processor, "enablePunc"));
    }

    @Test
    void sessionCreateShouldUseCallEffectiveFlags() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setEnablePunc(true);
        config.setEnableItn(true);
        config.setEnableDdc(true);
        VolcengineRealtimeWsClient client = new VolcengineRealtimeWsClient(
                config, "call-1", (action, msg, durationMs, speaker) -> {
                }, false, new CountDownLatch(1), new AtomicBoolean(true), new AtomicBoolean(false),
                true, "热词", 800, false, false, true);

        JsonObject event = ReflectionTestUtils.invokeMethod(client, "buildSessionCreateEvent");
        JsonObject request = event.getAsJsonObject("session").getAsJsonObject("extension").getAsJsonObject("request");

        assertFalse(request.get("enable_punc").getAsBoolean());
        assertFalse(request.get("enable_itn").getAsBoolean());
        assertTrue(request.get("enable_ddc").getAsBoolean());
        // Spring单例配置不被单通参数修改
        assertTrue(config.getEnablePunc());
    }
}
