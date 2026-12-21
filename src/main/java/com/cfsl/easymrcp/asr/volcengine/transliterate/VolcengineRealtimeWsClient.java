package com.cfsl.easymrcp.asr.volcengine.transliterate;

import com.cfsl.easymrcp.asr.ASRConstant;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.cfsl.easymrcp.common.EMConstant;
import com.cfsl.easymrcp.mrcp.AsrCallback;
import com.cfsl.easymrcp.utils.SipUtils;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 火山引擎豆包实时语音识别（Realtime 协议）WebSocket 协议适配器。
 * <p>
 * 上行：session.create 建会话，input_audio_buffer.append 持续送 base64 音频，session.close 收尾。
 * 下行：partial 事件推实时结果，completed 事件回最终结果，extension.segments 带说话人标签。
 */
@Slf4j
public class VolcengineRealtimeWsClient extends WebSocketListener {

    /** 会话建立前最多缓存的音频帧数，20ms 一帧约等于 3 秒。 */
    private static final int MAX_PENDING_FRAMES = 150;

    private static final String EVENT_PARTIAL = "conversation.item.input_audio_transcription.partial";
    private static final String EVENT_COMPLETED = "conversation.item.input_audio_transcription.completed";

    private final VolcengineAsrConfig config;
    private final String callId;
    private final AsrCallback callback;
    private final boolean stop;
    private final CountDownLatch countDownLatch;
    private final AtomicBoolean interruptEnable;
    private final AtomicBoolean pushAsrRealtimeResult;
    /** 是否开启说话人分离，优先取本次通话的AsrOptions。 */
    private final Boolean enableSpeakerInfo;
    /** 直传热词，多个值用逗号分隔，优先取本次通话的AsrOptions。 */
    private final String keywords;
    /** 服务端VAD句尾静音阈值，单位毫秒，优先取本次通话的AsrOptions。 */
    private final Integer silenceDurationMs;
    /** 是否返回标点，null时回退配置文件。 */
    private final Boolean enablePunc;
    /** 是否启用ITN，null时回退配置文件。 */
    private final Boolean enableItn;
    /** 是否启用DDC，null时回退配置文件。 */
    private final Boolean enableDdc;
    /** WebSocket 连接建立时刻，连接结束时刻与它的差值就是本次会话时长。 */
    private volatile long connectTimeMs;
    private final AtomicBoolean terminalStateReached = new AtomicBoolean(false);
    private final AtomicBoolean sessionReady = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final List<byte[]> pendingAudio = new ArrayList<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "volcengine-asr-close");
        thread.setDaemon(true);
        return thread;
    });

    private volatile WebSocket webSocket;
    private volatile boolean sessionCloseSent;
    private volatile long lastReportedDurationMs;
    private volatile boolean paragraphOpen = true;
    private volatile Runnable releaseTask;
    private volatile Runnable connectFailureListener;

    public VolcengineRealtimeWsClient(
            VolcengineAsrConfig config,
            String callId,
            AsrCallback callback,
            Boolean stop,
            CountDownLatch countDownLatch,
            AtomicBoolean interruptEnable,
            AtomicBoolean pushAsrRealtimeResult,
            Boolean enableSpeakerInfo,
            String keywords,
            Integer silenceDurationMs,
            Boolean enablePunc,
            Boolean enableItn,
            Boolean enableDdc) {
        this.config = config;
        this.callId = callId;
        this.callback = callback;
        this.stop = Boolean.TRUE.equals(stop);
        this.countDownLatch = countDownLatch;
        this.interruptEnable = interruptEnable;
        this.pushAsrRealtimeResult = pushAsrRealtimeResult;
        this.enableSpeakerInfo = enableSpeakerInfo;
        this.keywords = keywords;
        this.silenceDurationMs = silenceDurationMs;
        this.enablePunc = enablePunc;
        this.enableItn = enableItn;
        this.enableDdc = enableDdc;
    }

    @Override
    public void onOpen(WebSocket webSocket, Response response) {
        this.webSocket = webSocket;
        this.connectTimeMs = System.currentTimeMillis();
        log.info("豆包实时识别 WebSocket 连接已建立, callId={}", callId);
        JsonObject sessionCreate = buildSessionCreateEvent();
        boolean accepted = webSocket.send(sessionCreate.toString());
        if (!accepted) {
            log.warn("豆包实时识别 session.create 发送被拒绝, callId={}", callId);
            terminate("session.create 发送被拒绝");
            return;
        }
        if (Boolean.TRUE.equals(enableSpeakerInfo)) {
            // 测试用：确认说话人分离参数确实随 session.create 发出
            log.info("豆包实时识别 session.create 请求报文, callId={}, request={}", callId, sessionCreate);
        }
    }

    @Override
    public void onMessage(WebSocket webSocket, String text) {
        JsonObject message;
        try {
            message = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException ex) {
            log.warn("解析豆包实时识别消息失败, callId={}, text={}", callId, text, ex);
            return;
        }

        String type = getString(message, "type");
        if (type == null) {
            return;
        }

        switch (type) {
            case "session.created":
                sessionReady.set(true);
                releaseStartLatch();
                log.info("豆包实时识别会话已创建, callId={}", callId);
                flushPendingAudio();
                break;
            case "input_audio_buffer.speech_started":
                paragraphOpen = true;
                log.debug("豆包实时识别检测到语音开始, callId={}", callId);
                break;
            case EVENT_PARTIAL:
                handlePartial(message);
                break;
            case EVENT_COMPLETED:
                handleCompleted(message);
                break;
            case "session.closed":
                log.info("豆包实时识别会话正常结束, callId={}", callId);
                terminate("会话正常结束");
                break;
            case "error":
                // error 只表示本次请求被拒绝，会话仍可继续
                log.warn("豆包实时识别返回错误(会话可继续), callId={}, message={}", callId, text);
                break;
            case "session.failed":
                log.error("豆包实时识别会话失败, callId={}, message={}", callId, text);
                terminate("会话失败");
                break;
            default:
                log.debug("忽略豆包实时识别事件 {}, callId={}", type, callId);
                break;
        }
    }

    @Override
    public void onFailure(WebSocket webSocket, Throwable t, Response response) {
        boolean neverEstablished = !sessionReady.get();
        boolean retryable = neverEstablished && isRetryable(response);
        if (response != null) {
            log.error("豆包实时识别握手失败, callId={}, code={}, message={}, logId={}, body={}",
                    callId,
                    response.code(),
                    response.message(),
                    response.header("X-Tt-Logid"),
                    readErrorBody(response));
            response.close();
        }
        log.error("豆包实时识别 WebSocket 异常, callId={}", callId, t);
        terminate("WebSocket 异常");
        if (retryable && connectFailureListener != null) {
            log.warn("豆包实时识别连接属于可重试失败，交给上层重连, callId={}", callId);
            connectFailureListener.run();
        }
    }

    /**
     * 只有网络类错误（连接异常、5xx、限流、超时）才值得重连；
     * 401/403 这类鉴权失败和 4xx 参数错误重试也不会成功。
     */
    private boolean isRetryable(Response response) {
        if (response == null) {
            return true;
        }
        int code = response.code();
        return code >= 500 || code == 408 || code == 429;
    }

    /**
     * 读取握手失败时的响应体，服务端通常会在里面写清楚拒绝原因。
     * 只用 {@link ResponseBody#string()}，避免依赖不同 okhttp 版本间的 API 差异。
     */
    private String readErrorBody(Response response) {
        try {
            ResponseBody body = response.body();
            if (body == null) {
                return "";
            }
            String content = body.string();
            return content.length() > 2048 ? content.substring(0, 2048) : content;
        } catch (RuntimeException | IOException ex) {
            return "<响应体读取失败: " + ex.getMessage() + ">";
        }
    }

    @Override
    public void onClosed(WebSocket webSocket, int code, String reason) {
        log.info("豆包实时识别 WebSocket 已关闭, callId={}, code={}, reason={}", callId, code, reason);
        terminate("连接已关闭");
    }

    /**
     * 发送音频。会话尚未创建时先缓存，收到 session.created 后按序补发。
     */
    public void sendAudio(byte[] audio) {
        if (audio == null || audio.length == 0) {
            return;
        }
        if (!sessionReady.get() || webSocket == null) {
            bufferPendingAudio(audio);
            return;
        }
        webSocket.send(buildAppendEvent(audio).toString());
    }

    /**
     * 通话结束时收尾：先发 session.close，等服务端把尾句结果吐完再断开。
     * 若 2 秒内没等到 session.closed，则强制关闭。
     *
     * @param resourceReleaser 连接真正关闭后执行的资源释放动作
     */
    public void requestClose(Runnable resourceReleaser) {
        this.releaseTask = resourceReleaser;
        if (this.webSocket == null) {
            // 连接没建立成功，直接释放资源
            terminate("连接未建立");
            return;
        }
        sendSessionClose();
        try {
            scheduler.schedule(() -> terminate("关闭超时"), 2000, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            terminate("关闭超时");
        }
    }

    /**
     * 设置会话尚未建立就连接失败时的回调，由上层决定是否重连。
     */
    public void setConnectFailureListener(Runnable connectFailureListener) {
        this.connectFailureListener = connectFailureListener;
    }

    /** 会话是否已创建成功。 */
    public boolean isSessionReady() {
        return sessionReady.get();
    }

    private void sendSessionClose() {        if (sessionCloseSent) {
            return;
        }
        sessionCloseSent = true;
        WebSocket socket = this.webSocket;
        if (socket == null) {
            return;
        }
        JsonObject event = new JsonObject();
        event.addProperty("type", "session.close");
        event.addProperty("event_id", UUID.randomUUID().toString());
        boolean accepted = socket.send(event.toString());
        log.info("豆包实时识别 session.close 发送结果={}, callId={}", accepted, callId);
    }

    private void handlePartial(JsonObject message) {
        String text = getString(message, "partial_transcript");
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        log.info("豆包实时识别中间结果, callId={}, text={}", callId, text);
        if (paragraphOpen && interruptAllowed()) {
            callback.apply(ASRConstant.Interrupt, text, 0L, null);
            paragraphOpen = false;
            log.info("豆包实时识别触发打断回调, callId={}, text={}", callId, text);
        }
        if (isEnabled(pushAsrRealtimeResult)) {
            SipUtils.sendAsrRealTimeResultEvent(callId, EMConstant.VOLCENGINE, text);
        }
    }

    private void handleCompleted(JsonObject message) {
        String text = getString(message, "transcript");
        long durationMs = getAudioDurationMs(message);
        long delta = durationMs > lastReportedDurationMs ? durationMs - lastReportedDurationMs : 0L;

        logSpeakerSegments(message);

        // 说话人分离时按当前结果返回的说话人序号上报，不再只保留第一个说话人
        String speaker = resolveSpeaker(message);
        String resultText = resolveSpeakerText(message, text);
        if (Boolean.TRUE.equals(enableSpeakerInfo)) {
            log.info("豆包说话人分析结果, callId={}, speaker={}, 完整文本={}, 实际上报={}",
                    callId, speaker, text, resultText);
        }

        paragraphOpen = true;
        if (resultText == null || resultText.trim().isEmpty()) {
            // 没有文本不单独上报，但也不能推进已上报位置，否则这段时长会彻底丢失
            return;
        }
        log.info("豆包实时识别最终结果, callId={}, speaker={}, text={}", callId, speaker, resultText);
        if (!stop && !closed.get()) {
            callback.apply(ASRConstant.Result, resultText, delta, speaker);
            lastReportedDurationMs = Math.max(lastReportedDurationMs, durationMs);
        }
    }

    /**
     * 取当前最终结果对应的说话人序号。
     * 豆包一次最终结果只对应一个说话人；未开启说话人分离或未返回 segments 时为空。
     */
    private String resolveSpeaker(JsonObject message) {
        if (!Boolean.TRUE.equals(enableSpeakerInfo)) {
            return null;
        }
        JsonObject extension = getObject(message, "extension");
        JsonArray segments = extension == null ? null : getArray(extension, "segments");
        if (segments == null || segments.size() == 0) {
            return null;
        }
        for (JsonElement element : segments) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            String speaker = getString(element.getAsJsonObject(), "speaker");
            if (speaker != null && !speaker.trim().isEmpty()) {
                return speaker.trim();
            }
        }
        return null;
    }

    /**
     * 拼接当前最终结果的全部说话人文本。
     * 未开启说话人分离、未返回 segments 或 segments 中没有说话人标签时，沿用完整转写文本。
     */
    private String resolveSpeakerText(JsonObject message, String fallbackText) {
        if (!Boolean.TRUE.equals(enableSpeakerInfo)) {
            return fallbackText;
        }
        JsonObject extension = getObject(message, "extension");
        JsonArray segments = extension == null ? null : getArray(extension, "segments");
        if (segments == null || segments.size() == 0) {
            return fallbackText;
        }
        boolean hasSpeakerLabel = false;
        StringBuilder text = new StringBuilder();
        for (JsonElement element : segments) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject segment = element.getAsJsonObject();
            String segmentSpeaker = getString(segment, "speaker");
            if (segmentSpeaker != null && !segmentSpeaker.trim().isEmpty()) {
                hasSpeakerLabel = true;
            }
            String segmentText = getString(segment, "text");
            if (segmentText != null && !segmentText.trim().isEmpty()) {
                text.append(segmentText);
            }
        }
        if (!hasSpeakerLabel) {
            return fallbackText;
        }
        return text.toString();
    }

    /**
     * 说话人分离结果只在最终转写事件的 extension.segments 中返回，这里先记录日志，
     * 最终上报给平台的文本和说话人序号由 {@link #resolveSpeakerText} / {@link #resolveSpeaker} 统一提取。
     */
    private void logSpeakerSegments(JsonObject message) {
        if (!Boolean.TRUE.equals(enableSpeakerInfo)) {
            return;
        }
        // 测试用：先原样打出服务端返回的最终转写事件，确认 extension.segments 是否下发
        log.info("豆包实时识别最终转写事件原始报文, callId={}, message={}", callId, message);

        JsonObject extension = getObject(message, "extension");
        if (extension == null) {
            log.info("豆包说话人分离: 本句未返回 extension, callId={}", callId);
            return;
        }
        JsonArray segments = getArray(extension, "segments");
        if (segments == null || segments.size() == 0) {
            log.info("豆包说话人分离: 本句 segments 为空, callId={}, extension={}", callId, extension);
            return;
        }
        for (JsonElement element : segments) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject segment = element.getAsJsonObject();
            log.info("豆包说话人分离, callId={}, speaker={}, start={}ms, end={}ms, text={}",
                    callId,
                    getString(segment, "speaker"),
                    getString(segment, "start_ms"),
                    getString(segment, "end_ms"),
                    getString(segment, "text"));
        }
    }

    private JsonObject buildSessionCreateEvent() {
        JsonObject event = new JsonObject();
        event.addProperty("type", "session.create");
        event.addProperty("event_id", UUID.randomUUID().toString());

        JsonObject session = new JsonObject();
        session.addProperty("type", "transcription");

        JsonObject format = new JsonObject();
        format.addProperty("type", isBlank(config.getFormat()) ? "pcm" : config.getFormat());
        format.addProperty("rate", config.getSampleRate() == null ? EMConstant.VOIP_SAMPLE_RATE : config.getSampleRate());

        JsonObject transcription = new JsonObject();
        transcription.addProperty("model", isBlank(config.getModel()) ? "seed-asr-realtime-2.0" : config.getModel());
        transcription.addProperty("delay", isBlank(config.getDelay()) ? "medium" : config.getDelay());
        JsonArray keywordArray = buildKeywords();
        if (keywordArray != null) {
            transcription.add("keywords", keywordArray);
        }

        JsonObject turnDetection = new JsonObject();
        turnDetection.addProperty("type", "server_vad");
        turnDetection.addProperty("silence_duration_ms",
                silenceDurationMs == null ? 800 : silenceDurationMs);

        JsonObject input = new JsonObject();
        input.add("format", format);
        input.add("transcription", transcription);
        input.add("turn_detection", turnDetection);

        JsonObject audio = new JsonObject();
        audio.add("input", input);
        session.add("audio", audio);

        JsonObject request = new JsonObject();
        // 本次通话生效的开关优先，未下发时回退配置文件
        addBoolean(request, "enable_itn", enableItn != null ? enableItn : config.getEnableItn());
        addBoolean(request, "enable_punc", enablePunc != null ? enablePunc : config.getEnablePunc());
        addBoolean(request, "enable_ddc", enableDdc != null ? enableDdc : config.getEnableDdc());
        addBoolean(request, "show_words_timestamps", config.getShowWordsTimestamps());
        addBoolean(request, "enable_speaker_info", enableSpeakerInfo);
        addInteger(request, "ssd_mode", config.getSsdMode());
        JsonArray voiceprints = buildVoiceprints();
        if (voiceprints != null) {
            request.add("voiceprints", voiceprints);
        }

        JsonObject extension = new JsonObject();
        extension.add("request", request);
        event.add("extension", extension);

        event.add("session", session);
        return event;
    }

    private JsonObject buildAppendEvent(byte[] audio) {
        JsonObject event = new JsonObject();
        event.addProperty("type", "input_audio_buffer.append");
        event.addProperty("event_id", UUID.randomUUID().toString());
        event.addProperty("audio", Base64.getEncoder().encodeToString(audio));
        return event;
    }

    private JsonArray buildKeywords() {
        List<String> values = splitCsv(keywords);
        if (values.isEmpty()) {
            return null;
        }
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private JsonArray buildVoiceprints() {
        List<String> values = splitCsv(config.getVoiceprints());
        if (values.isEmpty()) {
            return null;
        }
        JsonArray array = new JsonArray();
        if (values.size() == 1) {
            // 只传一个元素且 group_id 不为空时，按声纹组匹配
            JsonObject item = new JsonObject();
            item.addProperty("group_id", values.get(0));
            array.add(item);
            return array;
        }
        for (String value : values) {
            JsonObject item = new JsonObject();
            item.addProperty("id", value);
            array.add(item);
        }
        return array;
    }

    private void bufferPendingAudio(byte[] audio) {
        synchronized (pendingAudio) {
            if (pendingAudio.size() >= MAX_PENDING_FRAMES) {
                pendingAudio.remove(0);
            }
            pendingAudio.add(audio);
        }
    }

    private void flushPendingAudio() {
        List<byte[]> snapshot;
        synchronized (pendingAudio) {
            if (pendingAudio.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(pendingAudio);
            pendingAudio.clear();
        }
        log.info("豆包实时识别补发会话建立前缓存的音频帧数={}, callId={}", snapshot.size(), callId);
        for (byte[] audio : snapshot) {
            webSocket.send(buildAppendEvent(audio).toString());
        }
    }

    private void terminate(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        terminalStateReached.set(true);
        reportRemainingDuration(reason);
        releaseStartLatch();
        WebSocket socket = this.webSocket;
        if (socket != null) {
            log.info("关闭豆包实时识别连接, callId={}, reason={}", callId, reason);
            socket.close(1000, reason);
        }
        Runnable task = this.releaseTask;
        if (task != null) {
            try {
                task.run();
            } catch (RuntimeException ex) {
                log.warn("释放豆包实时识别资源异常, callId={}", callId, ex);
            }
        }
        scheduler.shutdownNow();
    }

    /**
     * 会话结束时补齐厂家不回传的尾段时长。
     * <p>
     * 火山的 usage.audio_duration_ms 只表示“最后一句识别完成时处理到的位置”，
     * 最后一句之后的音频虽然照样计费，但不会再有事件回传。
     * 这里用 WebSocket 建立到结束的实际时长做差，补发一条空文本的时长事件，
     * 平台累加后的总时长就等于本次连接的实际时长。
     */
    private void reportRemainingDuration(String reason) {
        if (connectTimeMs <= 0L) {
            // 连接没建立起来，没有时长可报
            return;
        }
        long totalMs = System.currentTimeMillis() - connectTimeMs;
        long remainder = totalMs - lastReportedDurationMs;
        if (remainder <= 0L) {
            log.info("豆包实时识别结束, callId={}, 连接时长={}ms, 厂家累计={}ms, 无需补报, reason={}",
                    callId, totalMs, lastReportedDurationMs, reason);
            return;
        }
        log.info("豆包实时识别补报收尾时长, callId={}, 连接时长={}ms, 厂家累计={}ms, 补报={}ms, reason={}",
                callId, totalMs, lastReportedDurationMs, remainder, reason);
        callback.apply(ASRConstant.Result, "", remainder, null);
        lastReportedDurationMs = totalMs;
    }

    private long getAudioDurationMs(JsonObject message) {
        JsonObject usage = getObject(message, "usage");
        if (usage == null) {
            return lastReportedDurationMs;
        }
        JsonElement element = usage.get("audio_duration_ms");
        if (element == null || element.isJsonNull()) {
            return lastReportedDurationMs;
        }
        try {
            return element.getAsLong();
        } catch (RuntimeException ex) {
            return lastReportedDurationMs;
        }
    }

    private boolean interruptAllowed() {
        return Boolean.TRUE.equals(config.getInterruptEnabled()) && isEnabled(interruptEnable);
    }

    private boolean isEnabled(AtomicBoolean flag) {
        return flag != null && flag.get();
    }

    private void releaseStartLatch() {
        if (countDownLatch != null) {
            countDownLatch.countDown();
        }
    }

    private List<String> splitCsv(String value) {
        List<String> values = new ArrayList<>();
        if (value == null || value.trim().isEmpty()) {
            return values;
        }
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private void addBoolean(JsonObject target, String key, Boolean value) {
        if (value != null) {
            target.addProperty(key, value);
        }
    }

    private void addInteger(JsonObject target, String key, Integer value) {
        if (value != null) {
            target.addProperty(key, value);
        }
    }

    private JsonObject getObject(JsonObject root, String memberName) {
        if (root == null || !root.has(memberName)) {
            return null;
        }
        JsonElement element = root.get(memberName);
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        return element.getAsJsonObject();
    }

    private JsonArray getArray(JsonObject root, String memberName) {
        if (root == null || !root.has(memberName)) {
            return null;
        }
        JsonElement element = root.get(memberName);
        if (element == null || element.isJsonNull() || !element.isJsonArray()) {
            return null;
        }
        return element.getAsJsonArray();
    }

    private String getString(JsonObject root, String memberName) {
        if (root == null || !root.has(memberName)) {
            return null;
        }
        JsonElement element = root.get(memberName);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        return element.getAsString();
    }
}
