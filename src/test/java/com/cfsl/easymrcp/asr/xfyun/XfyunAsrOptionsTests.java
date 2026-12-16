package com.cfsl.easymrcp.asr.xfyun;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class XfyunAsrOptionsTests {

    @Test
    void emptyOptionsReturnsIndependentCopyOfBaseConfig() {
        XfyunAsrConfig base = baseConfig();

        XfyunAsrConfig effective = XfyunAsrOptions.resolve(base, null);

        assertNotSame(base, effective);
        assertEquals(base.getHostUrl(), effective.getHostUrl());
        assertEquals(base.getLanguage(), effective.getLanguage());
        assertEquals(base.getAccent(), effective.getAccent());
        assertEquals(base.getVadEos(), effective.getVadEos());
        assertEquals(base.getPtt(), effective.getPtt());
        assertEquals(base.getNunum(), effective.getNunum());
        assertEquals(base.getDwa(), effective.getDwa());
        assertEquals(base.getRlang(), effective.getRlang());
    }

    @Test
    void validOptionsOverrideConfiguredFields() {
        XfyunAsrConfig base = baseConfig();
        JSONObject options = new JSONObject();
        options.put("xfyunLanguage", "en_us");
        options.put("xfyunAccent", "sichuan");
        options.put("xfyunVadEos", 3000);
        options.put("xfyunPtt", false);
        options.put("xfyunNunum", true);
        options.put("xfyunDwa", false);
        options.put("xfyunRlang", "zh-hk");

        XfyunAsrConfig effective = XfyunAsrOptions.resolve(base, options);

        assertEquals("en_us", effective.getLanguage());
        assertEquals("sichuan", effective.getAccent());
        assertEquals(3000, effective.getVadEos());
        assertEquals(Boolean.FALSE, effective.getPtt());
        assertEquals(Boolean.TRUE, effective.getNunum());
        assertEquals(Boolean.FALSE, effective.getDwa());
        assertEquals("zh-hk", effective.getRlang());
    }

    @Test
    void invalidValuesFallBackToBaseConfig() {
        XfyunAsrConfig base = baseConfig();
        JSONObject options = new JSONObject();
        options.put("xfyunLanguage", "ja_jp");
        options.put("xfyunVadEos", 10001);
        options.put("xfyunRlang", "zh-tw");
        options.put("xfyunPtt", "not-a-boolean");
        options.put("xfyunAccent", 123);

        XfyunAsrConfig effective = XfyunAsrOptions.resolve(base, options);

        assertEquals(base.getLanguage(), effective.getLanguage());
        assertEquals(base.getVadEos(), effective.getVadEos());
        assertEquals(base.getRlang(), effective.getRlang());
        assertEquals(base.getPtt(), effective.getPtt());
        assertEquals(base.getAccent(), effective.getAccent());
    }

    @Test
    void stringBooleansAndNumbersAreAccepted() {
        JSONObject options = new JSONObject();
        options.put("xfyunPtt", "true");
        options.put("xfyunNunum", "false");
        options.put("xfyunDwa", "TRUE");
        options.put("xfyunVadEos", "1500");

        XfyunAsrConfig effective = XfyunAsrOptions.resolve(baseConfig(), options);

        assertEquals(Boolean.TRUE, effective.getPtt());
        assertEquals(Boolean.FALSE, effective.getNunum());
        assertEquals(Boolean.TRUE, effective.getDwa());
        assertEquals(1500, effective.getVadEos());
    }

    @Test
    void baseConfigIsNotModifiedAndAuthFieldsArePreserved() {
        XfyunAsrConfig base = baseConfig();
        JSONObject options = new JSONObject();
        options.put("xfyunLanguage", "en_us");
        options.put("xfyunAccent", "sichuan");
        options.put("xfyunUnknownKey", "value");

        XfyunAsrConfig effective = XfyunAsrOptions.resolve(base, options);

        assertEquals("zh_cn", base.getLanguage());
        assertEquals("mandarin", base.getAccent());
        assertEquals("test-host", effective.getHostUrl());
        assertEquals("app-id", effective.getAPPID());
        assertEquals("api-key", effective.getAPIKey());
        assertEquals("api-secret", effective.getAPISecret());
    }

    private XfyunAsrConfig baseConfig() {
        XfyunAsrConfig config = new XfyunAsrConfig();
        config.setHostUrl("test-host");
        config.setAPPID("app-id");
        config.setAPISecret("api-secret");
        config.setAPIKey("api-key");
        config.setLanguage("zh_cn");
        config.setAccent("mandarin");
        config.setVadEos(2000);
        config.setPtt(true);
        config.setNunum(true);
        config.setDwa(true);
        config.setRlang("zh-cn");
        return config;
    }
}
