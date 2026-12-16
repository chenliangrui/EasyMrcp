package com.cfsl.easymrcp.asr.xfyun;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.AsrOptionReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 讯飞听写通话级附加功能解析工具。
 *
 * <p>复制 Spring 单例配置后，只覆盖本次通话 AsrOptions 中合法的 xfyun* 参数；
 * 未配置、类型错误或不在候选范围内的项保持原配置值，避免并发通话互相影响。</p>
 */
@Slf4j
public final class XfyunAsrOptions {

    /** 讯飞听写当前只接入中文和英文，不引入小语种地址。 */
    private static final Set<String> SUPPORTED_LANGUAGES = new HashSet<String>(Arrays.asList("zh_cn", "en_us"));
    /** 繁体结果只支持简体/繁体香港两个值。 */
    private static final Set<String> SUPPORTED_RLANGS = new HashSet<String>(Arrays.asList("zh-cn", "zh-hk"));

    private XfyunAsrOptions() {
    }

    /**
     * 生成本次通话使用的配置副本。
     *
     * @param base    Spring 单例配置
     * @param options 通话级附加功能
     * @return 只属于本次通话的配置副本
     */
    public static XfyunAsrConfig resolve(XfyunAsrConfig base, JSONObject options) {
        XfyunAsrConfig effective = new XfyunAsrConfig();
        if (base != null) {
            BeanUtils.copyProperties(base, effective);
        }
        if (options == null || options.isEmpty()) {
            return effective;
        }

        AsrOptionReader reader = AsrOptionReader.of(options, "讯飞 ASR");

        String language = reader.string("xfyunLanguage");
        if (language != null) {
            if (SUPPORTED_LANGUAGES.contains(language)) {
                effective.setLanguage(language);
            } else {
                log.warn("讯飞 ASR 识别语言不在支持范围，忽略该值: key=xfyunLanguage, value={}", language);
            }
        }

        String accent = reader.string("xfyunAccent");
        if (accent != null) {
            effective.setAccent(accent);
        }

        Double vadEos = reader.number("xfyunVadEos");
        if (vadEos != null) {
            if (vadEos >= 0.0d && vadEos <= 10000.0d) {
                effective.setVadEos((int) Math.round(vadEos));
            } else {
                log.warn("讯飞 ASR 后端点静音超出范围，忽略该值: key=xfyunVadEos, value={}", vadEos);
            }
        }

        Boolean ptt = reader.bool("xfyunPtt");
        if (ptt != null) {
            effective.setPtt(ptt);
        }

        Boolean nunum = reader.bool("xfyunNunum");
        if (nunum != null) {
            effective.setNunum(nunum);
        }

        Boolean dwa = reader.bool("xfyunDwa");
        if (dwa != null) {
            effective.setDwa(dwa);
        }

        String rlang = reader.string("xfyunRlang");
        if (rlang != null) {
            if (SUPPORTED_RLANGS.contains(rlang)) {
                effective.setRlang(rlang);
            } else {
                log.warn("讯飞 ASR 繁体结果取值不支持，忽略该值: key=xfyunRlang, value={}", rlang);
            }
        }
        return effective;
    }
}
