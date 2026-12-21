package com.cfsl.easymrcp.asr.volcengine.dictation;

import com.cfsl.easymrcp.asr.ASRConstant;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.cfsl.easymrcp.common.EMConstant;
import com.cfsl.easymrcp.mrcp.AsrCallback;
import com.cfsl.easymrcp.utils.ReSample;
import com.cfsl.easymrcp.utils.SipUtils;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 火山引擎一句话语音识别（大模型流式输入模式 bigmodel_nostream）WebSocket 二进制协议适配器。
 * <p>
 * 上行：full client request 下发识别参数，audio only request 持续送 gzip 后的 PCM，
 * 音频包不带自定义序号（由服务端自动编号），最后一包用 flags=0b0010 表示音频结束（负包）。
 * 下行：full server response 返回识别结果，收尾包（flags 带 0b0010）表示本句识别完成。
 * <p>
 * 该模式服务端只在音频超过 15s 或收到负包后返回文本，没有逐字中间结果，
 * 因此本实现不做打断回调，识别结果只在收到收尾包时回传一次，随后关闭连接；
 * 下一句话识别由 {@link com.cfsl.easymrcp.asr.AsrHandler#reCreate()} 重新建连。
 */
@Slf4j
public class VolcengineNostreamWsClient extends WebSocketListener {

    /** 会话就绪前最多缓存的音频帧数，2048 字节约 128ms 一帧，约等于 12 秒。 */
    private static final int MAX_PENDING_FRAMES = 100;

    /** bigmodel 目前只支持 16k 采样率。 */
    private static final int ASR_SAMPLE_RATE = 16000;

    /** 16k、16bit、单声道：1 毫秒音频对应 32 字节。 */
    private static final int BYTES_PER_MS = ASR_SAMPLE_RATE * 2 / 1000;

    /** 发送负包后等待服务端返回结果的最长时间。 */
    private static final long RESULT_TIMEOUT_MS = 8000L;

    // 二进制协议常量，详见火山「大模型流式语音识别API」协议详情
    private static final int PROTOCOL_VERSION = 0x01;
    private static final int HEADER_SIZE_UNIT = 0x01;
    private static final int MESSAGE_TYPE_FULL_CLIENT_REQUEST = 0x01;
    private static final int MESSAGE_TYPE_AUDIO_ONLY_REQUEST = 0x02;
    private static final int MESSAGE_TYPE_FULL_SERVER_RESPONSE = 0x09;
    private static final int MESSAGE_TYPE_SERVER_ERROR_RESPONSE = 0x0F;
    private static final int FLAG_NO_SEQUENCE = 0x00;
    /** 解析响应时判断是否带了 sequence。 */
    private static final int FLAG_POS_SEQUENCE = 0x01;
    /** 不带序号，仅指示这是最后一包（负包）。 */
    private static final int FLAG_LAST_NO_SEQUENCE = 0x02;
    private static final int SERIALIZATION_NONE = 0x00;
    private static final int SERIALIZATION_JSON = 0x01;
    private static final int COMPRESSION_GZIP = 0x01;

    private final VolcengineAsrConfig config;
    private final String callId;
    private final AsrCallback callback;
    private final boolean stop;
    private final CountDownLatch countDownLatch;
    /** 本次通话生效的热词，优先取AsrOptions里的hotwordData。 */
    private final String keywords;
    /** 本次通话生效的识别语种，为空时回退配置文件。 */
    private final String language;
    /** 本次通话生效的标点开关，null时回退配置文件。 */
    private final Boolean punctuation;
    /** 本次通话生效的ITN开关，null时回退配置文件。 */
    private final Boolean itn;
    /** 本次通话生效的DDC开关，null时回退配置文件。 */
    private final Boolean ddc;
    /** 本次通话生效的分句开关，null时回退配置文件。 */
    private final Boolean showUtterances;
    /** 是否开启说话人分离，优先取本次通话的AsrOptions。 */
    private final Boolean enableSpeakerInfo;
    /** 服务端VAD静音判停阈值（end_window_size），单位毫秒，优先取本次通话的AsrOptions。 */
    private final Integer silenceDurationMs;
    /** 是否允许中间识别结果触发打断。 */
    private final AtomicBoolean interruptEnable;
    /** 是否实时推送中间识别结果供前端展示。 */
    private final AtomicBoolean pushAsrRealtimeResult;
    /** RTP 层已经做过 8k->16k 重采样，这里不再重复重采样。 */
    private final boolean resampled;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "volcengine-dictation-timeout");
        thread.setDaemon(true);
        return thread;
    });

    private final Object sendLock = new Object();
    private final List<byte[]> pendingAudio = new ArrayList<>();
    private final StringBuilder resultText = new StringBuilder();
    private final AtomicBoolean reported = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile WebSocket webSocket;
    private volatile boolean sessionReady;
    private volatile boolean eofSent;
    /** 保留最后一帧音频，作为负包发送，避免发出空音频被服务端判为空音频错误。 */
    private volatile byte[] tailAudio;
    /** 已经发出的音频包数量，仅用于日志。 */
    private volatile int sentPackets;
    private volatile long sentBytes;
    private volatile long vendorDurationMs;
    private volatile Runnable releaseTask;
    /** 本句是否还能用中间结果触发一次打断，收到最终结果后重置。 */
    private boolean paragraphOpen = true;
    /** 当前识别结果对应的说话人序号，未开启说话人分离时为空。 */
    private volatile String currentSpeaker;

    public VolcengineNostreamWsClient(
            VolcengineAsrConfig config,
            String callId,
            AsrCallback callback,
            Boolean stop,
            CountDownLatch countDownLatch,
            String keywords,
            String language,
            Boolean punctuation,
            Boolean itn,
            Boolean ddc,
            Boolean showUtterances,
            Boolean enableSpeakerInfo,
            Integer silenceDurationMs,
            AtomicBoolean interruptEnable,
            AtomicBoolean pushAsrRealtimeResult) {
        this.config = config;
        this.callId = callId;
        this.callback = callback;
        this.stop = Boolean.TRUE.equals(stop);
        this.countDownLatch = countDownLatch;
        this.keywords = keywords;
        this.language = language;
        this.punctuation = punctuation;
        this.itn = itn;
        this.ddc = ddc;
        this.showUtterances = showUtterances;
        this.enableSpeakerInfo = enableSpeakerInfo;
        this.silenceDurationMs = silenceDurationMs;
        this.interruptEnable = interruptEnable;
        this.pushAsrRealtimeResult = pushAsrRealtimeResult;
        this.resampled = "upsample8kTo16k".equals(config.getReSample());
    }

    @Override
    public void onOpen(WebSocket webSocket, Response response) {
        this.webSocket = webSocket;
        log.info("火山一句话识别 WebSocket 连接已建立, callId={}, logId={}", callId, response.header("X-Tt-Logid"));
        String sessionJson = buildSessionPayload().toString();
        boolean accepted = webSocket.send(ByteString.of(buildFullClientRequest(sessionJson)));
        if (!accepted) {
            log.warn("火山一句话识别 full client request 发送被拒绝, callId={}", callId);
            terminate("full client request 发送被拒绝");
            return;
        }
        log.info("火山一句话识别 full client request 已发送, callId={}, request={}", callId, sessionJson);
        synchronized (sendLock) {
            sessionReady = true;
            flushPendingAudio();
        }
        releaseStartLatch();
    }

    @Override
    public void onMessage(WebSocket webSocket, ByteString bytes) {
        try {
            handleBinaryMessage(bytes.toByteArray());
        } catch (RuntimeException ex) {
            log.warn("解析火山一句话识别响应失败, callId={}", callId, ex);
        }
    }

    @Override
    public void onMessage(WebSocket webSocket, String text) {
        // 正常链路只下发二进制帧，收到文本帧基本是鉴权或参数类提示，先记录便于排查
        log.warn("火山一句话识别收到非二进制消息, callId={}, text={}", callId, text);
    }

    @Override
    public void onFailure(WebSocket webSocket, Throwable t, Response response) {
        if (closed.get()) {
            // 主动关闭连接后 reader 会以 EOF 收尾，这不是异常，不需要打错误日志
            log.debug("火山一句话识别连接关闭后的读结束, callId={}, message={}", callId, t.getMessage());
            return;
        }
        if (response != null) {
            log.error("火山一句话识别握手失败, callId={}, code={}, message={}, logId={}, body={}",
                    callId,
                    response.code(),
                    response.message(),
                    response.header("X-Tt-Logid"),
                    readErrorBody(response));
            response.close();
        }
        log.error("火山一句话识别 WebSocket 异常, callId={}", callId, t);
        // 已经送完音频但没拿到结果时，把已识别到的文本回传，避免上层一直等不到识别完成
        if (eofSent) {
            finish("WebSocket 异常");
            return;
        }
        terminate("WebSocket 异常");
    }

    @Override
    public void onClosed(WebSocket webSocket, int code, String reason) {
        log.info("火山一句话识别 WebSocket 已关闭, callId={}, code={}, reason={}", callId, code, reason);
        if (eofSent) {
            finish("连接已关闭");
            return;
        }
        terminate("连接已关闭");
    }

    /**
     * 发送一句话的音频，会话未就绪时先缓存，full client request 发出后按序补发。
     */
    public void sendAudio(byte[] audio) {
        if (audio == null || audio.length == 0) {
            return;
        }
        byte[] normalized = normalizeAudio(audio);
        synchronized (sendLock) {
            if (closed.get() || eofSent) {
                return;
            }
            if (!sessionReady || webSocket == null) {
                bufferPendingAudio(normalized);
                return;
            }
            // 上一帧作为本包发出，当前帧留作下一包，保证最后一包始终带音频
            if (tailAudio != null) {
                sendAudioFrame(tailAudio, false);
            }
            tailAudio = normalized;
        }
    }

    /**
     * 通知服务端本句话音频已结束：把保留的最后一帧作为负包发出，等待最终识别结果。
     */
    public void sendEof() {
        synchronized (sendLock) {
            if (closed.get() || eofSent) {
                return;
            }
            eofSent = true;
            if (!sessionReady || webSocket == null) {
                // 连接还没就绪，full client request 发出后由 flushPendingAudio 补发负包
                log.info("火山一句话识别连接未就绪，负包等待补发, callId={}", callId);
                scheduleResultTimeout();
                return;
            }
            sendTailFrameAsLast();
        }
        scheduleResultTimeout();
    }

    /**
     * 通话结束时立即关闭连接，不再等待识别结果。
     */
    public void close(String reason) {
        terminate(reason);
    }

    /**
     * 设置连接关闭后要执行的资源释放动作。
     * 一句话每句一连接，必须在连接结束后释放本次的 HTTP 客户端，否则长通话会累积线程。
     */
    public void setReleaseTask(Runnable releaseTask) {
        this.releaseTask = releaseTask;
    }

    public boolean isSessionReady() {
        return sessionReady;
    }

    /**
     * 是否已经发送过负包（本句音频已送完，正在等服务端结果）。
     */
    public boolean isEofSent() {
        return eofSent;
    }

    private void flushPendingAudio() {
        List<byte[]> snapshot;
        synchronized (pendingAudio) {
            snapshot = new ArrayList<>(pendingAudio);
            pendingAudio.clear();
        }
        if (!snapshot.isEmpty()) {
            log.info("火山一句话识别补发会话建立前缓存的音频帧数={}, callId={}", snapshot.size(), callId);
        }
        for (byte[] audio : snapshot) {
            if (tailAudio != null) {
                sendAudioFrame(tailAudio, false);
            }
            tailAudio = audio;
        }
        if (eofSent) {
            // 音频已经结束但连接才就绪，这里补发负包
            sendTailFrameAsLast();
        }
    }

    private void sendTailFrameAsLast() {
        byte[] tail = this.tailAudio;
        this.tailAudio = null;
        sendAudioFrame(tail == null ? new byte[0] : tail, true);
    }

    private void sendAudioFrame(byte[] audio, boolean last) {
        WebSocket socket = this.webSocket;
        if (socket == null) {
            return;
        }
        int packet = ++sentPackets;
        boolean accepted = socket.send(ByteString.of(buildAudioRequest(audio, last)));
        if (!accepted) {
            log.warn("火山一句话识别音频包发送被拒绝, callId={}, packet={}, last={}", callId, packet, last);
            return;
        }
        if (audio.length > 0) {
            sentBytes += audio.length;
        }
        if (last) {
            log.info("火山一句话识别负包已发送, callId={}, packet={}, 音频时长约={}ms",
                    callId, packet, sentBytes / BYTES_PER_MS);
        }
    }

    private void handleBinaryMessage(byte[] data) {
        if (data.length < 4) {
            log.warn("火山一句话识别响应长度异常, callId={}, length={}", callId, data.length);
            return;
        }
        int headerSize = (data[0] & 0x0F) * 4;
        int messageType = (data[1] >> 4) & 0x0F;
        int flags = data[1] & 0x0F;
        int compression = data[2] & 0x0F;

        if (messageType == MESSAGE_TYPE_SERVER_ERROR_RESPONSE) {
            handleErrorFrame(data, headerSize);
            return;
        }
        if (messageType != MESSAGE_TYPE_FULL_SERVER_RESPONSE) {
            log.debug("忽略火山一句话识别消息类型 {}, callId={}", messageType, callId);
            return;
        }

        int offset = Math.max(headerSize, 4);
        // flags 最低位为 1 时，header 之后是 4 字节 sequence
        if ((flags & FLAG_POS_SEQUENCE) != 0) {
            offset += 4;
        }
        if (data.length < offset + 4) {
            log.warn("火山一句话识别响应缺少 payload size, callId={}", callId);
            return;
        }
        long payloadSize = readUInt32(data, offset);
        offset += 4;
        int available = data.length - offset;
        if (available <= 0) {
            return;
        }
        int size = (int) Math.min(payloadSize > 0 ? payloadSize : available, available);
        byte[] payload = new byte[size];
        System.arraycopy(data, offset, payload, 0, size);
        if (compression == COMPRESSION_GZIP) {
            payload = gzipDecompress(payload);
        }
        String json = new String(payload, StandardCharsets.UTF_8);
        JsonObject message;
        try {
            message = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException ex) {
            log.warn("火山一句话识别响应不是合法 JSON, callId={}, json={}", callId, json, ex);
            return;
        }
        // flags 的 0b0010 位表示这是最后一包的识别结果
        boolean lastFrame = (flags & 0x02) != 0;
        handleResult(message, lastFrame);
    }

    private void handleResult(JsonObject message, boolean lastFrame) {
        JsonObject result = getObject(message, "result");
        JsonObject audioInfo = getObject(message, "audio_info");
        long durationMs = getLong(audioInfo, "duration");
        if (durationMs > 0) {
            vendorDurationMs = durationMs;
        }
        String rawText = result == null ? null : getString(result, "text");
        if (isBlank(rawText)) {
            // 部分中间结果只在 utterances 中返回文本，这里兜底拼接，避免中间内容被丢弃
            rawText = joinUtteranceTexts(result);
        }
        // 空文本的音频回执帧较多，仅在调试日志中输出；有文本或最后一包时输出完整报文
        if (!isBlank(rawText) || lastFrame) {
            log.info("火山一句话识别收到识别报文, callId={}, lastFrame={}, message={}", callId, lastFrame, message);
        } else {
            log.debug("火山一句话识别音频回执, callId={}, lastFrame={}, message={}", callId, lastFrame, message);
        }
        logSpeakerUtterances(result);
        // 开启说话人分离时按当前结果提取说话人序号并保留全部说话人文本，未返回说话人标签时回退完整文本
        String speaker = resolveSpeaker(result);
        if (speaker != null) {
            currentSpeaker = speaker;
        }
        String resolvedText = resolveSpeakerText(result, rawText);
        if (resolvedText != null && !resolvedText.trim().isEmpty()) {
            String segment = resolvedText.trim();
            String current = resultText.toString();
            if (!current.isEmpty() && segment.startsWith(current)) {
                // 服务端返回的是累计文本，直接替换，避免同一句被拼接两次
                resultText.setLength(0);
                resultText.append(segment);
            } else if (!current.isEmpty() && current.startsWith(segment)) {
                // 回退或修正后的最终文本可能比中间累计文本短，最终结果直接以最新结果为准
                resultText.setLength(0);
                resultText.append(segment);
            } else if (!current.equals(segment)) {
                // 超过 15s 的音频会按段返回文本，这里按顺序拼接
                resultText.append(segment);
            }
            if (lastFrame) {
                log.info("火山一句话识别最终结果, callId={}, text={}", callId, segment);
            } else if (isIntermediateResult(result, rawText)) {
                log.info("火山一句话识别中间结果, callId={}, text={}", callId, segment);
                handleIntermediateResult(segment);
            } else {
                // definite=true 的分句结果已经稳定，不能再作为中间结果打断或实时推送
                log.info("火山一句话识别分句最终结果, callId={}, text={}", callId, segment);
            }
        }
        if (lastFrame) {
            paragraphOpen = true;
            finish("收到最后一包结果");
        }
    }

    /**
     * 判断非最后一包响应是否属于真正的中间结果。
     * 火山返回的 utterances 中 definite=true 表示该分句已最终确定，这类结果即使还没收到最后一包也不能按中间结果处理。
     */
    private boolean isIntermediateResult(JsonObject result, String text) {
        if (isBlank(text)) {
            return false;
        }
        JsonArray utterances = result == null ? null : getArray(result, "utterances");
        if (utterances == null || utterances.size() == 0) {
            // 没有分句信息时，非最后一包的文本按中间结果处理
            return true;
        }
        boolean hasDefinite = false;
        boolean hasNonDefiniteText = false;
        for (JsonElement element : utterances) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject utterance = element.getAsJsonObject();
            if ("true".equalsIgnoreCase(getString(utterance, "definite"))) {
                hasDefinite = true;
            } else if (!isBlank(getString(utterance, "text"))) {
                hasNonDefiniteText = true;
            }
        }
        if (hasNonDefiniteText) {
            return true;
        }
        if (hasDefinite) {
            return false;
        }
        return true;
    }

    /**
     * 处理非最后一包的中间识别结果：按需触发打断并推送实时结果给前端。
     * 同段只打断一次，最终结果只走 Result 回调，避免前端重复展示。
     */
    private void handleIntermediateResult(String text) {
        if (paragraphOpen && Boolean.TRUE.equals(config.getInterruptEnabled()) && isEnabled(interruptEnable)) {
            callback.apply(ASRConstant.Interrupt, text, 0L, null);
            paragraphOpen = false;
            log.info("火山一句话识别触发打断回调, callId={}, text={}", callId, text);
        }
        if (isEnabled(pushAsrRealtimeResult)) {
            SipUtils.sendAsrRealTimeResultEvent(callId, EMConstant.VOLCENGINE, text);
            log.info("火山一句话识别实时结果已推送, callId={}, text={}", callId, text);
        }
    }

    private boolean showUtterancesEnabled() {
        if (Boolean.TRUE.equals(enableSpeakerInfo)) {
            // 开启说话人分离时必须同时返回分句信息，否则拿不到说话人标签
            return true;
        }
        Boolean configured = showUtterances != null ? showUtterances : config.getShowUtterances();
        return Boolean.TRUE.equals(configured);
    }

    /**
     * 取当前结果对应的说话人序号。
     * 一句话识别一次只返回一个说话人；未开启说话人分离或未返回 utterances 时为空。
     */
    private String resolveSpeaker(JsonObject result) {
        if (!Boolean.TRUE.equals(enableSpeakerInfo) || result == null) {
            return null;
        }
        JsonArray utterances = getArray(result, "utterances");
        if (utterances == null || utterances.size() == 0) {
            return null;
        }
        for (JsonElement element : utterances) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            String speakerId = utteranceSpeaker(element.getAsJsonObject());
            if (!isBlank(speakerId)) {
                return speakerId.trim();
            }
        }
        return null;
    }

    /**
     * 拼接当前结果的全部说话人文本。
     * 未开启说话人分离、未返回 utterances 或 utterances 中没有说话人标签时，沿用完整识别文本。
     */
    private String resolveSpeakerText(JsonObject result, String fallbackText) {
        if (!Boolean.TRUE.equals(enableSpeakerInfo) || result == null) {
            return fallbackText;
        }
        JsonArray utterances = getArray(result, "utterances");
        if (utterances == null || utterances.size() == 0) {
            return fallbackText;
        }
        boolean hasSpeakerLabel = false;
        StringBuilder text = new StringBuilder();
        for (JsonElement element : utterances) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject utterance = element.getAsJsonObject();
            String speakerId = utteranceSpeaker(utterance);
            if (!isBlank(speakerId)) {
                hasSpeakerLabel = true;
            }
            String utteranceText = getString(utterance, "text");
            if (utteranceText != null && !utteranceText.trim().isEmpty()) {
                text.append(utteranceText);
            }
        }
        if (!hasSpeakerLabel) {
            return fallbackText;
        }
        return text.toString();
    }

    private String utteranceSpeaker(JsonObject utterance) {
        // 一句话识别的 speaker_id 位于 utterances[].additions 中，兼容直接放在 utterance 上的结构
        JsonObject additions = getObject(utterance, "additions");
        String speaker = additions == null ? null : getString(additions, "speaker_id");
        if (isBlank(speaker)) {
            speaker = getString(utterance, "speaker_id");
        }
        return isBlank(speaker) ? getString(utterance, "speaker") : speaker;
    }

    private String joinUtteranceTexts(JsonObject result) {
        if (result == null) {
            return null;
        }
        JsonArray utterances = getArray(result, "utterances");
        if (utterances == null || utterances.size() == 0) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (JsonElement element : utterances) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            String utteranceText = getString(element.getAsJsonObject(), "text");
            if (utteranceText != null && !utteranceText.trim().isEmpty()) {
                text.append(utteranceText);
            }
        }
        return text.length() == 0 ? null : text.toString();
    }

    private void logSpeakerUtterances(JsonObject result) {
        if (result == null || !showUtterancesEnabled()) {
            return;
        }
        JsonArray utterances = getArray(result, "utterances");
        if (utterances == null || utterances.size() == 0) {
            return;
        }
        for (JsonElement element : utterances) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject utterance = element.getAsJsonObject();
            log.info("火山一句话识别分句, callId={}, definite={}, speaker={}, start={}ms, end={}ms, text={}",
                    callId,
                    getString(utterance, "definite"),
                    utteranceSpeaker(utterance),
                    getString(utterance, "start_time"),
                    getString(utterance, "end_time"),
                    getString(utterance, "text"));
        }
    }

    private boolean isEnabled(AtomicBoolean flag) {
        return flag != null && flag.get();
    }

    private void handleErrorFrame(byte[] data, int headerSize) {
        int offset = Math.max(headerSize, 4);
        if (data.length < offset + 8) {
            log.error("火山一句话识别的错误帧长度异常, callId={}", callId);
            finish("服务端错误");
            return;
        }
        long code = readUInt32(data, offset);
        long size = readUInt32(data, offset + 4);
        offset += 8;
        int available = data.length - offset;
        int messageSize = (int) Math.min(size > 0 ? size : available, available);
        String message = new String(data, offset, messageSize, StandardCharsets.UTF_8);
        log.error("火山一句话识别服务端返回错误, callId={}, code={}, message={}", callId, code, message);
        finish("服务端返回错误 " + code);
    }

    private void scheduleResultTimeout() {
        try {
            scheduler.schedule(() -> finish("等待结果超时"), RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            log.warn("火山一句话识别结果超时任务调度失败, callId={}", callId, ex);
        }
    }

    /**
     * 回传本句识别结果并关闭连接。只有一次机会，避免重复推送 RecognitionComplete。
     */
    private void finish(String reason) {
        if (!reported.compareAndSet(false, true)) {
            return;
        }
        String text = resultText.toString();
        long durationMs = Math.max(vendorDurationMs, sentBytes / BYTES_PER_MS);
        String speaker = currentSpeaker;
        log.info("火山一句话识别结束, callId={}, reason={}, speaker={}, 文本长度={}, 时长={}ms",
                callId, reason, speaker, text.length(), durationMs);
        if (!stop && !closed.get()) {
            callback.apply(ASRConstant.Result, text, durationMs, speaker);
        }
        terminate(reason);
    }

    private void terminate(String reason) {
        if (!closed.compareAndSet(false, true)) {
            scheduler.shutdownNow();
            return;
        }
        releaseStartLatch();
        WebSocket socket = this.webSocket;
        if (socket != null) {
            log.info("关闭火山一句话识别连接, callId={}, reason={}", callId, reason);
            socket.close(1000, reason == null ? "" : reason);
        }
        Runnable task = this.releaseTask;
        if (task != null) {
            this.releaseTask = null;
            try {
                task.run();
            } catch (RuntimeException ex) {
                log.warn("释放火山一句话识别连接资源异常, callId={}", callId, ex);
            }
        }
        scheduler.shutdownNow();
    }

    private JsonObject buildSessionPayload() {
        JsonObject root = new JsonObject();

        JsonObject user = new JsonObject();
        user.addProperty("uid", callId == null ? UUID.randomUUID().toString() : callId);
        root.add("user", user);

        JsonObject audio = new JsonObject();
        audio.addProperty("format", "pcm");
        audio.addProperty("rate", ASR_SAMPLE_RATE);
        audio.addProperty("bits", 16);
        audio.addProperty("channel", 1);
        // 本次通话生效的语种优先，未下发时回退配置文件
        String effectiveLanguage = language != null ? language : config.getLanguage();
        if (!isBlank(effectiveLanguage)) {
            audio.addProperty("language", effectiveLanguage.trim());
        }
        root.add("audio", audio);

        JsonObject request = new JsonObject();
        request.addProperty("model_name", "bigmodel");
        addBoolean(request, "enable_itn", itn != null ? itn : config.getEnableItn());
        addBoolean(request, "enable_punc", punctuation != null ? punctuation : config.getEnablePunc());
        addBoolean(request, "enable_ddc", ddc != null ? ddc : config.getEnableDdc());
        addBoolean(request, "show_utterances", showUtterancesEnabled());
        // 说话人分离开关，开启后服务端在 utterances 分句中返回 speaker_id
        addBoolean(request, "enable_speaker_info", enableSpeakerInfo);
        // VAD 静音判停阈值，对应一句话识别的 end_window_size 参数
        addInteger(request, "end_window_size",
                silenceDurationMs != null ? silenceDurationMs : config.getSilenceDurationMs());

        JsonObject context = buildCorpusContext();
        if (context != null) {
            JsonObject corpus = new JsonObject();
            // corpus.context 需要传字符串形式的 JSON
            corpus.addProperty("context", context.toString());
            request.add("corpus", corpus);
        }
        root.add("request", request);
        return root;
    }

    /**
     * 直传热词，映射为 bigmodel 的 corpus.context.hotwords。
     */
    private JsonObject buildCorpusContext() {
        List<String> keywords = splitCsv(this.keywords);
        if (keywords.isEmpty()) {
            return null;
        }
        JsonArray hotwords = new JsonArray();
        for (String keyword : keywords) {
            JsonObject item = new JsonObject();
            item.addProperty("word", keyword);
            hotwords.add(item);
        }
        JsonObject context = new JsonObject();
        context.add("hotwords", hotwords);
        return context;
    }

    private byte[] buildFullClientRequest(String json) {
        byte[] payload = gzipCompress(json.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 8);
        out.write(generateHeader(MESSAGE_TYPE_FULL_CLIENT_REQUEST, FLAG_NO_SEQUENCE, SERIALIZATION_JSON, COMPRESSION_GZIP), 0, 4);
        writeUInt32(out, payload.length);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    private byte[] buildAudioRequest(byte[] audio, boolean last) {
        byte[] payload = gzipCompress(audio);
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 8);
        // 不携带自定义序号：服务端会把 full client request 记为第 1 包并自动编号，
        // 自己编号会和自动编号冲突，报 autoAssignedSequence mismatch
        out.write(generateHeader(MESSAGE_TYPE_AUDIO_ONLY_REQUEST,
                last ? FLAG_LAST_NO_SEQUENCE : FLAG_NO_SEQUENCE,
                SERIALIZATION_NONE,
                COMPRESSION_GZIP), 0, 4);
        writeUInt32(out, payload.length);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    private byte[] generateHeader(int messageType, int flags, int serialization, int compression) {
        byte[] header = new byte[4];
        header[0] = (byte) ((PROTOCOL_VERSION << 4) | HEADER_SIZE_UNIT);
        header[1] = (byte) ((messageType << 4) | flags);
        header[2] = (byte) ((serialization << 4) | compression);
        header[3] = 0x00;
        return header;
    }

    private void bufferPendingAudio(byte[] audio) {
        synchronized (pendingAudio) {
            if (pendingAudio.size() >= MAX_PENDING_FRAMES) {
                pendingAudio.remove(0);
            }
            pendingAudio.add(audio);
        }
    }

    /**
     * bigmodel 只接受 16k 音频：RTP 层没开 8k->16k 重采样时，这里逐帧升采样。
     */
    private byte[] normalizeAudio(byte[] audio) {
        if (resampled) {
            return audio;
        }
        return ReSample.resampleFrame(audio);
    }

    private byte[] gzipCompress(byte[] data) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(data == null ? 0 : data.length / 2, 32));
             GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            if (data != null && data.length > 0) {
                gzip.write(data);
            }
            // 空音频也要输出合法的 gzip 流，避免服务端解压失败
            gzip.finish();
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("压缩音频数据失败", ex);
        }
    }

    private byte[] gzipDecompress(byte[] data) {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(data.length * 4, 256));
            byte[] buffer = new byte[4096];
            int read;
            while ((read = gzip.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("解压识别结果失败", ex);
        }
    }

    private long readUInt32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private void writeUInt32(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private String readErrorBody(Response response) {
        try {
            if (response.body() == null) {
                return "";
            }
            String content = response.body().string();
            return content.length() > 2048 ? content.substring(0, 2048) : content;
        } catch (RuntimeException | IOException ex) {
            return "<响应体读取失败: " + ex.getMessage() + ">";
        }
    }

    private void releaseStartLatch() {
        if (countDownLatch != null) {
            countDownLatch.countDown();
        }
    }

    private List<String> splitCsv(String value) {
        List<String> values = new ArrayList<>();
        if (isBlank(value)) {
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

    private long getLong(JsonObject root, String memberName) {
        if (root == null || !root.has(memberName)) {
            return 0L;
        }
        JsonElement element = root.get(memberName);
        if (element == null || element.isJsonNull()) {
            return 0L;
        }
        try {
            return element.getAsLong();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }
}
