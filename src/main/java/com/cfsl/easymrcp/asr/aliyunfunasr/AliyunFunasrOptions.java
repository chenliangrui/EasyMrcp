package com.cfsl.easymrcp.asr.aliyunfunasr;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.AsrOptionReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;

/**
 * 阿里云 FunASR 通话级附加功能解析工具。
 *
 * <p>复制 Spring 单例配置后，只覆盖本次通话 AsrOptions 中合法且非空的 aliyun* 参数，
 * 未配置、类型错误或越界的项保持原配置值，避免并发通话互相影响。</p>
 */
@Slf4j
public final class AliyunFunasrOptions {

    private AliyunFunasrOptions() {
    }

    /**
     * 生成本次通话使用的配置副本。
     *
     * @param base                     Spring 单例配置
     * @param options                  通话级附加功能
     * @param withMaxSentenceSilence  一句话识别由本地 VAD 分句，只有实时转写才覆盖句尾静音
     * @return 只属于本次通话的配置副本
     */
    public static AliyunFunasrConfig resolve(AliyunFunasrConfig base, JSONObject options, boolean withMaxSentenceSilence) {
        AliyunFunasrConfig effective = new AliyunFunasrConfig();
        if (base != null) {
            BeanUtils.copyProperties(base, effective);
        }
        if (options == null || options.isEmpty()) {
            return effective;
        }

        AsrOptionReader reader = AsrOptionReader.of(options, "阿里云 FunASR");

        String languageHints = reader.string("aliyunLanguageHints");
        if (languageHints != null) {
            effective.setLanguageHints(languageHints);
        }

        Boolean multiThresholdMode = reader.bool("aliyunMultiThresholdMode");
        if (multiThresholdMode != null) {
            effective.setMultiThresholdModeEnabled(multiThresholdMode);
        }

        Double speechNoiseThreshold = reader.number("aliyunSpeechNoiseThreshold");
        if (speechNoiseThreshold != null) {
            if (speechNoiseThreshold >= -1.0d && speechNoiseThreshold <= 1.0d) {
                effective.setSpeechNoiseThreshold(speechNoiseThreshold);
            } else {
                log.warn("阿里云 FunASR 语音/噪音阈值超出范围，忽略该值: key=aliyunSpeechNoiseThreshold, value={}", speechNoiseThreshold);
            }
        }

        if (withMaxSentenceSilence) {
            Double maxSentenceSilence = reader.number("aliyunMaxSentenceSilence");
            if (maxSentenceSilence != null) {
                if (maxSentenceSilence >= 200.0d && maxSentenceSilence <= 6000.0d) {
                    effective.setMaxSentenceSilence((int) Math.round(maxSentenceSilence));
                } else {
                    log.warn("阿里云 FunASR 句尾静音超出范围，忽略该值: key=aliyunMaxSentenceSilence, value={}", maxSentenceSilence);
                }
            }
        }
        return effective;
    }
}
