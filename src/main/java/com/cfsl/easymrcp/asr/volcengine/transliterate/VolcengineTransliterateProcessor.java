package com.cfsl.easymrcp.asr.volcengine.transliterate;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.AsrHandler;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.cfsl.easymrcp.mrcp.AsrCallback;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 火山引擎豆包实时语音识别处理器（长时间转写模式）。
 * 负责长连接创建、音频持续转发和资源回收，协议细节由 {@link VolcengineRealtimeWsClient} 处理。
 */
@Slf4j
public class VolcengineTransliterateProcessor extends AsrHandler {

    /** 豆包实时语音识别默认接入地址。 */
    public static final String DEFAULT_REALTIME_URL = "wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime";

    /**
     * 默认资源 ID（豆包流式语音识别 2.0 小时版）。
     * 缺少 X-Api-Resource-Id 时握手会直接返回 401 Unauthorized。
     * 并发版请改成 volc.seedasr.sauc.concurrent。
     */
    public static final String DEFAULT_RESOURCE_ID = "volc.seedasr.sauc.duration";

    /** 会话建立前的最大重连次数，用于抵御 DNS 抖动、握手失败等瞬时错误。 */
    private static final int MAX_CONNECT_RETRY = 3;

    // 本对接支持的AsrOptions key，与平台asr_config.features中的key约定一致。
    // 说话人分离开关（布尔）
    private static final String OPTION_SPEAKER_DIARIZATION = "speakerDiarization";
    // 直传热词，多个值用逗号分隔
    private static final String OPTION_HOTWORD_DATA = "hotwordData";
    // 服务端句尾静音阈值，单位毫秒
    private static final String OPTION_MAX_SENTENCE_SILENCE = "maxSentenceSilence";

    private final VolcengineAsrConfig config;
    private final WebSocketFactory webSocketFactory;
    private final ScheduledExecutorService retryScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "volcengine-asr-retry");
        thread.setDaemon(true);
        return thread;
    });

    private OkHttpClient client;
    private Request request;
    private AsrCallback callbackProxy;
    private VolcengineRealtimeWsClient wsClient;
    private WebSocket webSocket;
    private volatile int connectRetryCount;
    private volatile boolean closing;

    // 本次通话解析后的AsrOptions，未配置的项沿用配置文件默认值
    private Boolean enableSpeakerInfo;
    private String keywords;
    private Integer silenceDurationMs;

    public VolcengineTransliterateProcessor(VolcengineAsrConfig volcengineAsrConfig) {
        this(volcengineAsrConfig, new DefaultWebSocketFactory());
    }

    VolcengineTransliterateProcessor(VolcengineAsrConfig volcengineAsrConfig, WebSocketFactory webSocketFactory) {
        this.config = volcengineAsrConfig;
        this.webSocketFactory = webSocketFactory;
    }

    /**
     * 建立豆包实时识别长连接，并注入当前通话上下文。
     */
    @Override
    public void create() {
        // 先解析本次通话的AsrOptions，未配置的项沿用配置文件
        parseAsrOptions();

        callbackProxy = (action, msg, audioDurationMs) -> {
            AsrCallback callback = getCallback();
            if (callback != null) {
                callback.apply(action, msg, audioDurationMs);
            }
        };

        client = webSocketFactory.createClient();

        String url = config.getRealtimeUrl() == null || config.getRealtimeUrl().trim().isEmpty()
                ? DEFAULT_REALTIME_URL
                : config.getRealtimeUrl().trim();
        String apiKey = config.getApiKey() == null ? "" : config.getApiKey();
        String resourceId = config.getResourceId() == null || config.getResourceId().trim().isEmpty()
                ? DEFAULT_RESOURCE_ID
                : config.getResourceId().trim();
        log.info("豆包实时识别配置: url={}, apiKey={}, resourceId={}, model={}, delay={}, sampleRate={}, 说话人分离={}, callId={}",
                url,
                apiKey.isEmpty() ? "未配置" : "已配置(长度=" + apiKey.length() + ")",
                resourceId,
                config.getModel(),
                config.getDelay(),
                config.getSampleRate(),
                enableSpeakerInfo,
                getCallId());
        if (apiKey.isEmpty()) {
            log.error("豆包实时识别 API Key 为空，握手必然返回 401，请配置 volcengine-asr.api-key, callId={}", getCallId());
        }

        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("X-Api-Key", apiKey)
                .header("X-Api-Resource-Id", resourceId);
        request = builder.build();
        openSocket();
    }

    /**
     * 解析本次通话的AsrOptions：未配置或值非法的项沿用配置文件默认值。
     * 各厂商只解析自己支持的key，未知key直接忽略。
     */
    private void parseAsrOptions() {
        enableSpeakerInfo = config.getEnableSpeakerInfo();
        keywords = config.getKeywords();
        silenceDurationMs = config.getSilenceDurationMs();

        JSONObject options = getAsrOptions();
        if (options == null) {
            return;
        }
        if (options.containsKey(OPTION_SPEAKER_DIARIZATION)) {
            Boolean value = options.getBoolean(OPTION_SPEAKER_DIARIZATION);
            if (value != null) {
                enableSpeakerInfo = value;
            }
        }
        if (options.containsKey(OPTION_HOTWORD_DATA)) {
            String value = options.getString(OPTION_HOTWORD_DATA);
            if (value != null && !value.trim().isEmpty()) {
                keywords = value.trim();
            }
        }
        if (options.containsKey(OPTION_MAX_SENTENCE_SILENCE)) {
            Integer value = options.getInteger(OPTION_MAX_SENTENCE_SILENCE);
            if (value != null) {
                silenceDurationMs = value;
            }
        }
    }

    private void openSocket() {
        VolcengineRealtimeWsClient newWsClient = new VolcengineRealtimeWsClient(
                config,
                getCallId(),
                callbackProxy,
                stop,
                getCountDownLatch(),
                getInterruptEnable(),
                getPushAsrRealtimeResult(),
                enableSpeakerInfo,
                keywords,
                silenceDurationMs
        );
        newWsClient.setConnectFailureListener(this::scheduleConnectRetry);
        wsClient = newWsClient;
        webSocket = webSocketFactory.open(client, request, newWsClient);
    }

    /**
     * 会话尚未建立就连接失败时重连，避免一次 DNS 抖动导致整通电话没有识别结果。
     */
    private void scheduleConnectRetry() {
        if (closing || client == null) {
            return;
        }
        if (connectRetryCount >= MAX_CONNECT_RETRY) {
            log.error("豆包实时识别连接重试已达上限 {} 次，本通电话放弃识别, callId={}",
                    MAX_CONNECT_RETRY, getCallId());
            return;
        }
        connectRetryCount++;
        long delayMs = 1000L * connectRetryCount;
        log.warn("豆包实时识别连接失败，{}ms 后第 {}/{} 次重试, callId={}",
                delayMs, connectRetryCount, MAX_CONNECT_RETRY, getCallId());
        try {
            retryScheduler.schedule(this::openSocket, delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            log.warn("豆包实时识别重试调度失败, callId={}", getCallId(), ex);
        }
    }

    /**
     * 将整段通话的 PCM 音频持续发送到豆包实时识别连接。
     */
    @Override
    public void receive(byte[] pcmData) {
        if (wsClient != null) {
            wsClient.sendAudio(pcmData);
        }
    }

    /**
     * 长时间转写模式由服务端 VAD 分句，不在此处主动收句。
     */
    @Override
    public void sendEof() {
    }

    /**
     * 通话结束时发送 session.close，等待服务端返回尾句结果后再释放连接。
     */
    @Override
    public void asrClose() {
        closing = true;
        retryScheduler.shutdownNow();

        WebSocket currentSocket = this.webSocket;
        OkHttpClient currentClient = this.client;
        VolcengineRealtimeWsClient currentWsClient = this.wsClient;
        this.webSocket = null;
        this.client = null;
        this.wsClient = null;

        if (currentWsClient != null) {
            currentWsClient.requestClose(() -> {
                if (currentSocket != null) {
                    currentSocket.close(1000, "正常关闭");
                }
                shutdownClient(currentClient);
            });
            return;
        }

        if (currentSocket != null) {
            currentSocket.close(1000, "正常关闭");
        }
        shutdownClient(currentClient);
    }

    private void shutdownClient(OkHttpClient okHttpClient) {
        if (okHttpClient == null) {
            return;
        }
        try {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        } catch (RuntimeException ex) {
            log.warn("释放豆包实时识别 HTTP 客户端资源异常", ex);
        }
    }

    interface WebSocketFactory {
        OkHttpClient createClient();

        WebSocket open(OkHttpClient client, Request request, WebSocketListener listener);
    }

    private static final class DefaultWebSocketFactory implements WebSocketFactory {
        @Override
        public OkHttpClient createClient() {
            // 长时间静音时服务端不下发数据，靠 ping 保活
            return new OkHttpClient.Builder()
                    .pingInterval(20, TimeUnit.SECONDS)
                    .build();
        }

        @Override
        public WebSocket open(OkHttpClient client, Request request, WebSocketListener listener) {
            return client.newWebSocket(request, listener);
        }
    }
}
