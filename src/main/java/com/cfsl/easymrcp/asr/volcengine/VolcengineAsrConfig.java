package com.cfsl.easymrcp.asr.volcengine;

import com.cfsl.easymrcp.domain.AsrConfig;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

/**
 * 火山引擎豆包实时语音识别（Realtime 协议）配置，映射 {@code volcengine-asr.*} 配置项。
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
     */
    private String resourceId;

    /** Realtime 协议 WebSocket 接入地址。 */
    private String realtimeUrl;

    /** 识别模型，固定为 seed-asr-realtime-2.0。 */
    private String model;

    /** 识别档位 low/medium/high，说话人分离仅 medium、high 支持。 */
    private String delay;

    /** 音频格式，pcm/wav/mp3/ogg。 */
    private String format;

    /** 音频采样率，服务端会把非 16000 的输入重采样到 16000 识别。 */
    private Integer sampleRate;

    /** 服务端 VAD 句尾静音阈值，单位毫秒。 */
    private Integer silenceDurationMs;

    /** 是否开启文本规范化。 */
    private Boolean enableItn;

    /** 是否开启标点。 */
    private Boolean enablePunc;

    /** 是否开启语义顺滑。 */
    private Boolean enableDdc;

    /** 是否返回字词时间戳。 */
    private Boolean showWordsTimestamps;

    /** 是否开启说话人分离，结果在最终转写事件的 extension.segments 中返回。 */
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
