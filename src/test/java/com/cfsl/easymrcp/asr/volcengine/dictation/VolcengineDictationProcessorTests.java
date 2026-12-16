package com.cfsl.easymrcp.asr.volcengine.dictation;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VolcengineDictationProcessorTests {

    @Test
    void resolveKeywordsShouldPreferHotwordDataAndIgnoreEmpty() {
        VolcengineDictationProcessor processor = newProcessor();
        processor.setAsrOptions(JSONObject.parseObject("{\"hotwordData\":\" 你好, 再见 \"}"));

        assertEquals("你好, 再见", ReflectionTestUtils.invokeMethod(processor, "resolveKeywords"));

        processor.setAsrOptions(JSONObject.parseObject("{\"hotwordData\":\"  \"}"));
        assertEquals("配置热词", ReflectionTestUtils.invokeMethod(processor, "resolveKeywords"));
    }

    private VolcengineDictationProcessor newProcessor() {
        VolcengineAsrConfig config = new VolcengineAsrConfig();
        config.setKeywords("配置热词");
        config.setLanguage("zh-CN");
        config.setEnablePunc(true);
        return new VolcengineDictationProcessor(config);
    }
}
