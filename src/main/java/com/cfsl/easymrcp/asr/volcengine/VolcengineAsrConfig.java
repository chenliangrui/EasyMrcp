package com.cfsl.easymrcp.asr.volcengine;

import com.cfsl.easymrcp.domain.AsrConfig;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

/**
 * 火山引擎豆包语音识别配置，映射 {@code volcengine-asr.*} 配置项。
 * <p>
 * transliterate（实时转写）走 Realtime 协议，dictation（一句话识别）走大模型流式输入协议，
 * 两者共用 {@code api-key} 与 {@code resource-id}。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "volcengine-asr")
@EqualsAndHashCode(callSuper = true)
@PropertySource(value = {"classpath:asr/volcengine-asr.properties", "file:asr/volcengine-asr.properties"}, ignoreResourceNotFound = true)
public class VolcengineAsrConfig extends AsrConfig {

    /** 火山引擎控制台 API Key。 */
    private String apiKey;

    /**
     * 资源 ID，会作为 X-Api-Resource-Id 请求头发送，缺失会导致握手 401。
     * 默认 volc.seedasr.sauc.duration（2.0 小时版），并发版为 volc.seedasr.sauc.concurrent。
     * 实时转写与一句话识别共用该资源。
     */
    private String resourceId;

    /** Realtime 协议 WebSocket 接入地址（transliterate 模式使用）。 */
    private String realtimeUrl;

    /** 大模型流式输入协议 WebSocket 接入地址（dictation 模式使用）。 */
    private String nostreamUrl;

    /** 识别模型，固定为 seed-asr-realtime-2.0。 */
    private String model;

    /** 识别档位 low/medium/high，说话人分离仅 medium、high 支持。 */
    private String delay;

    /** 音频格式，pcm/wav/mp3/ogg。 */
    private String format;

    /**
     * 音频采样率，实时转写下服务端会把非 16000 的输入重采样到 16000 识别。
     * 一句话识别固定按 16000 发送，是否升采样由 re-sample 决定。
     */
    private Integer sampleRate;

    /**
     * 识别语种，仅一句话识别（大模型流式输入模式）支持，如 zh-CN、en-US。
     * 留空时由模型自动识别中英文及方言。
     */
    private String language;

    /** 一句话识别是否返回分句信息（show_utterances）。 */
    private Boolean showUtterances;

    /**
     * 服务端 VAD 静音判停阈值，单位毫秒。
     * 实时转写映射为 turn_detection.silence_duration_ms，一句话识别映射为 end_window_size。
     */
    private Integer silenceDurationMs;

    /** 是否开启文本规范化。 */
    private Boolean enableItn;

    /** 是否开启标点。 */
    private Boolean enablePunc;

    /** 是否开启语义顺滑。 */
    private Boolean enableDdc;

    /** 是否返回字词时间戳。 */
    private Boolean showWordsTimestamps;

    /**
     * 是否开启说话人分离，结果在分句/转写结果中返回。
     * 实时转写映射为 enable_speaker_info，一句话识别映射为 enable_speaker_info 并自动开启 show_utterances。
     */
    private Boolean enableSpeakerInfo;

    /** 说话人分离版本参数，官方实时链路示例值为 2。 */
    private Integer ssdMode;

    /**
     * 声纹列表，多个值用逗号分隔。
     * 只传一个值时按声纹组 group_id 匹配，传多个值时按声纹 id 列表匹配。
     */
    private String voiceprints;

    /** 直传热词，多个值用逗号分隔。 */
    private String keywords;

    /**
     * 是否允许中间识别结果触发打断（打断正在播报的 TTS）。
     * 默认关闭，避免通话中误打断。
     */
    private Boolean interruptEnabled;
}
