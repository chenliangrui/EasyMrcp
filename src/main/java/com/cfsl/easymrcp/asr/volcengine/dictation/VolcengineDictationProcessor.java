package com.cfsl.easymrcp.asr.volcengine.dictation;

import com.cfsl.easymrcp.asr.AsrHandler;
import com.cfsl.easymrcp.asr.AsrOptionReader;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.cfsl.easymrcp.mrcp.AsrCallback;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 火山引擎豆包一句话语音识别处理器（大模型流式输入模式 bigmodel_nostream）。
 * <p>
 * 一句话模式由本地 VAD 分句：每检测到一句话就建立一次连接，音频送完后发送负包，
 * 服务端返回该句识别结果后立即关闭连接；下一句话由 {@link AsrHandler} 重新建连。
 * 协议细节由 {@link VolcengineNostreamWsClient} 处理。
 */
@Slf4j
public class VolcengineDictationProcessor extends AsrHandler {

    /** 大模型流式语音识别 - 流式输入模式（一句话）默认接入地址。 */
    public static final String DEFAULT_NOSTREAM_URL = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_nostream";

    /**
     * 默认资源 ID（豆包流式语音识别 2.0 小时版），与实时转写共用同一个资源。
     * 并发版请改成 volc.seedasr.sauc.concurrent。
     */
    public static final String DEFAULT_RESOURCE_ID = "volc.seedasr.sauc.duration";

    // 本对接支持的AsrOptions key，与实时转写保持一致的约定
    private static final String OPTION_HOTWORD_DATA = "hotwordData";
    /** 识别语种，仅一句话识别支持，如 zh-CN、en-US。 */
    private static final String OPTION_LANGUAGE = "volcengineLanguage";
    /** 是否返回标点。 */
    private static final String OPTION_PUNCTUATION = "volcenginePunctuation";
    /** 是否启用顺滑（ITN）。 */
    private static final String OPTION_ITN = "volcengineItn";
    /** 是否启用语义顺滑（DDC）。 */
    private static final String OPTION_DDC = "volcengineDdc";
    /** 是否返回分句信息。 */
    private static final String OPTION_SHOW_UTTERANCES = "volcengineShowUtterances";
    /** 说话人分离开关（布尔）。 */
    private static final String OPTION_SPEAKER_DIARIZATION = "speakerDiarization";
    /** 服务端VAD静音判停阈值，单位毫秒。 */
    private static final String OPTION_MAX_SENTENCE_SILENCE = "maxSentenceSilence";
    /** 服务端VAD静音判停阈值默认值，与官方文档保持一致。 */
    private static final int DEFAULT_END_WINDOW_SIZE_MS = 800;

    private final VolcengineAsrConfig config;
    private final WebSocketFactory webSocketFactory;

    private OkHttpClient client;
    private VolcengineNostreamWsClient wsClient;
    private WebSocket webSocket;

    public VolcengineDictationProcessor(VolcengineAsrConfig volcengineAsrConfig) {
        this(volcengineAsrConfig, new DefaultWebSocketFactory());
    }

    VolcengineDictationProcessor(VolcengineAsrConfig volcengineAsrConfig, WebSocketFactory webSocketFactory) {
        this.config = volcengineAsrConfig;
        this.webSocketFactory = webSocketFactory;
    }

    /**
     * 为一句话建立一次识别连接。
     */
    @Override
    public void create() {
        // 通话建立时会先创建一条空闲连接，检测到第一句语音时又会重新建连，这里先回收上一条空闲连接
        closeIdleConnection();

        AsrCallback callbackProxy = (action, msg, audioDurationMs, speaker) -> {
            AsrCallback callback = getCallback();
            if (callback != null) {
                callback.apply(action, msg, audioDurationMs, speaker);
            }
        };

        String url = config.getNostreamUrl() == null || config.getNostreamUrl().trim().isEmpty()
                ? DEFAULT_NOSTREAM_URL
                : config.getNostreamUrl().trim();
        String apiKey = config.getApiKey() == null ? "" : config.getApiKey();
        String resourceId = config.getResourceId() == null || config.getResourceId().trim().isEmpty()
                ? DEFAULT_RESOURCE_ID
                : config.getResourceId().trim();
        String keywords = resolveKeywords();
        // 本次通话生效的豆包参数：AsrOptions 优先，为空或类型不匹配时沿用配置文件
        AsrOptionReader reader = AsrOptionReader.of(getAsrOptions(), "豆包一句话识别", getCallId());
        String language = reader.string(OPTION_LANGUAGE, config.getLanguage());
        Boolean punctuation = reader.bool(OPTION_PUNCTUATION, config.getEnablePunc());
        Boolean itn = reader.bool(OPTION_ITN, config.getEnableItn());
        Boolean ddc = reader.bool(OPTION_DDC, config.getEnableDdc());
        Boolean showUtterances = reader.bool(OPTION_SHOW_UTTERANCES, config.getShowUtterances());
        Boolean enableSpeakerInfo = reader.bool(OPTION_SPEAKER_DIARIZATION, config.getEnableSpeakerInfo());
        Integer silenceDurationMs = resolveSilenceDurationMs(reader);
        log.info("豆包一句话识别配置: url={}, apiKey={}, resourceId={}, 语言={}, 标点={}, ITN={}, DDC={}, 分句={}, 说话人分离={}, 静音判停={}ms, 热词={}, 16k重采样={}, callId={}",
                url,
                apiKey.isEmpty() ? "未配置" : "已配置(长度=" + apiKey.length() + ")",
                resourceId,
                language,
                punctuation,
                itn,
                ddc,
                showUtterances,
                enableSpeakerInfo,
                silenceDurationMs,
                keywords,
                "upsample8kTo16k".equals(config.getReSample()),
                getCallId());
        if (apiKey.isEmpty()) {
            log.error("豆包一句话识别 API Key 为空，握手必然返回 401，请配置 volcengine-asr.api-key, callId={}", getCallId());
        }
        if (!"upsample8kTo16k".equals(config.getReSample())) {
            // bigmodel 只接受 16k 音频，这里逐帧升采样，代价是 CPU 略高
            log.info("豆包一句话识别未开启 volcengine-asr.re-sample，将在客户端把 8k 音频升采样到 16k, callId={}", getCallId());
        }

        wsClient = new VolcengineNostreamWsClient(
                config,
                getCallId(),
                callbackProxy,
                stop,
                getCountDownLatch(),
                keywords,
                language,
                punctuation,
                itn,
                ddc,
                showUtterances,
                enableSpeakerInfo,
                silenceDurationMs,
                getInterruptEnable(),
                getPushAsrRealtimeResult()
        );
        OkHttpClient thisClient = webSocketFactory.createClient();
        // 一句话连接拿到结果后即关闭，这里同时释放本次连接占用的 HTTP 客户端资源
        wsClient.setReleaseTask(() -> shutdownClient(thisClient));
        client = thisClient;

        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("X-Api-Key", apiKey)
                .header("X-Api-Resource-Id", resourceId)
                .header("X-Api-Request-Id", UUID.randomUUID().toString())
                .header("X-Api-Sequence", "-1")
                .header("X-Api-Connect-Id", UUID.randomUUID().toString());
        webSocket = webSocketFactory.open(client, builder.build(), wsClient);
    }

    /**
     * 把 VAD 判定为有效语音的音频转发给当前这句话的连接。
     */
    @Override
    public void receive(byte[] pcmData) {
        if (wsClient != null) {
            wsClient.sendAudio(pcmData);
        }
    }

    /**
     * VAD 判定一句话结束：通知服务端音频已送完，等待最终识别结果。
     */
    @Override
    public void sendEof() {
        if (wsClient != null) {
            wsClient.sendEof();
        }
    }

    /**
     * 通话结束时关闭当前这句话的连接，下一次识别会重新建连。
     */
    @Override
    public void asrClose() {
        VolcengineNostreamWsClient currentWsClient = this.wsClient;
        WebSocket currentSocket = this.webSocket;
        OkHttpClient currentClient = this.client;
        this.wsClient = null;
        this.webSocket = null;
        this.client = null;

        if (currentWsClient != null) {
            currentWsClient.close("通话结束");
        } else if (currentSocket != null) {
            currentSocket.close(1000, "正常关闭");
        }
        shutdownClient(currentClient);
    }

    /**
     * 回收还没开始送音频的空闲连接，避免一通电话里残留多条 WebSocket。
     * 已经送过负包、正在等结果的连接由它自己收到结果或超时后关闭，不能在这里打断。
     */
    private void closeIdleConnection() {
        VolcengineNostreamWsClient previous = this.wsClient;
        if (previous == null || previous.isEofSent()) {
            return;
        }
        log.info("回收上一条空闲的豆包一句话识别连接, callId={}", getCallId());
        previous.close("空闲连接回收");
    }

    /**
     * 解析本次通话的静音判停阈值，映射为服务端 end_window_size 参数。
     * 未配置或超出官方范围 [300, 5000] 时使用默认值 800ms。
     */
    private Integer resolveSilenceDurationMs(AsrOptionReader reader) {
        Integer value = reader.integer(OPTION_MAX_SENTENCE_SILENCE, config.getSilenceDurationMs());
        if (value == null) {
            return DEFAULT_END_WINDOW_SIZE_MS;
        }
        if (value < 300 || value > 5000) {
            log.warn("豆包一句话识别静音阈值超出范围[300,5000]，使用默认值{}, callId={}, value={}",
                    DEFAULT_END_WINDOW_SIZE_MS, getCallId(), value);
            return DEFAULT_END_WINDOW_SIZE_MS;
        }
        return value;
    }

    /**
     * 解析本次通话的热词：AsrOptions 里的 hotwordData 优先，未配置时沿用配置文件。
     * 其他厂商专属的 option key 直接忽略。
     */
    private String resolveKeywords() {
        return AsrOptionReader.of(getAsrOptions(), "豆包一句话识别", getCallId())
                .string(OPTION_HOTWORD_DATA, config.getKeywords());
    }

    private void shutdownClient(OkHttpClient okHttpClient) {
        if (okHttpClient == null) {
            return;
        }
        try {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        } catch (RuntimeException ex) {
            log.warn("释放豆包一句话识别 HTTP 客户端资源异常", ex);
        }
    }

    interface WebSocketFactory {
        OkHttpClient createClient();

        WebSocket open(OkHttpClient client, Request request, WebSocketListener listener);
    }

    private static final class DefaultWebSocketFactory implements WebSocketFactory {
        @Override
        public OkHttpClient createClient() {
            // 一句话连接生命周期很短，只保留建立连接的超时控制
            return new OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .build();
        }

        @Override
        public WebSocket open(OkHttpClient client, Request request, WebSocketListener listener) {
            return client.newWebSocket(request, listener);
        }
    }
}
