package com.cfsl.easymrcp.tts;

import com.cfsl.easymrcp.common.EMConstant;
import com.cfsl.easymrcp.common.ProcessorCreator;
import com.cfsl.easymrcp.mrcp.TtsCallback;
import com.cfsl.easymrcp.rtp.MrcpConnection;
import com.cfsl.easymrcp.rtp.NettyAudioRingBuffer;
import com.cfsl.easymrcp.utils.SpringUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 管理一通电话中的tts相关的操作
 * 主要侧重于与不同厂家tts客户端的集成，处理音频流、控制tts客户端生命周期等操作
 */
@Slf4j
public class TtsHandler implements MrcpConnection {
    @Getter
    @Setter
    private String callId;
    @Getter
    @Setter
    private Map<String, TtsCallback> callbacks = new HashMap<>();
    @Getter
    boolean stop = false;
    @Getter
    protected String reSample;
    @Getter
    protected int skipBytesInTheEndPacket;
    // 音频处理器
    private NettyTtsRtpProcessor rtpProcessor;

    // tts对接厂商处理器
    @Setter
    @Getter
    private TtsProcessor ttsProcessor;

    /**
     * tts版本号，一通电话中每次调用tts都会递增，多次异步tts时会对版本进行比较，小于当前版本号的音频将会丢弃
     * 避免多次tts时由于tts异步的网络问题导致多段音频混合
     */
    private AtomicInteger ttsVersion = new AtomicInteger(0);

    @Override
    public void create(String remoteIp, int remotePort, int mediaType, int frameBytes, int sendIntervalMs) {
        try {
            // 创建RTP处理器
            rtpProcessor = new NettyTtsRtpProcessor(remoteIp, remotePort, mediaType, frameBytes, sendIntervalMs);
        } catch (Exception e) {
            log.error("初始化TTS失败: {}", e.getMessage(), e);
            throw new RuntimeException("初始化TTS失败", e);
        }
    }

    public void startRtpSender() {
        rtpProcessor.startRtpSender();
    }

    public void setRtpChannel(Channel channel) {
        rtpProcessor.setRtpChannel(channel);
    }

    public void setReSample(String reSample) {
        this.reSample = reSample;
        rtpProcessor.setReSample(reSample);
    }

    public void setSkipBytesInTheEndPacket(int skipBytesInTheEndPacket) {
        this.skipBytesInTheEndPacket = skipBytesInTheEndPacket;
        rtpProcessor.setSkipBytesInTheEndPacket(skipBytesInTheEndPacket);
    }

    /**
     * 注入通话标识（callId），用于把处理/发送调度线程的日志与具体通话对应起来。
     * 需要在 create() 之后调用。
     */
    public void setTag(String tag) {
        if (rtpProcessor != null) {
            rtpProcessor.setTag(tag);
        }
    }

    public void addCallback(String ttsEngineId, TtsCallback callback) {
        callbacks.put(ttsEngineId, callback);
    }

    public TtsCallback getCallback(String ttsEngineId) {
        return callbacks.get(ttsEngineId);
    }

    public void removeCallback(String ttsEngineId) {
        callbacks.remove(ttsEngineId);
    }

    /**
     * 迭代tts版本
     * @param pre 是否预加载
     * @return
     */
    public int newTtsVersion(String pre) {
        if (pre.equals("pre")) {
            return ttsVersion.get() + 1;
        } else {
            return ttsVersion.addAndGet(1);
        }
    }

    public int getTtsVersion() {
        return ttsVersion.get();
    }

    public void transmit(String id, TtsRequest request, String pre, String ttsEngineId) {
        if (!pre.equals("pre")) rtpProcessor.setCallback(getCallback(ttsEngineId));
        ProcessorCreator ttsChose = SpringUtils.getBean(ProcessorCreator.class);
        if (pre.equals("playPre")) {
            log.debug("播放预加载");
            newTtsVersion(pre);
            ttsProcessor.playPreLoad(ttsEngineId);
        } else {
            if (ttsProcessor == null) {
                // 懒加载tts引擎，没有参数则使用配置文件中的默认值
                ttsProcessor = ttsChose.getTtsProcessor(id);
            }
            // 设置对接的tts引擎
            TtsEngine ttsEngine = ttsChose.createTtsEngine(id, ttsProcessor, pre, ttsEngineId);
            if (pre.equals("pre")) {
                ByteBufAllocator allocator = ByteBufAllocator.DEFAULT;
                NettyAudioRingBuffer nettyAudioRingBuffer = new NettyAudioRingBuffer(allocator, EMConstant.VOIP_SAMPLE_RATE, 30, true);// TTS模式
                ttsEngine.setNettyAudioRingBuffer(nettyAudioRingBuffer);
            }
            ttsProcessor.createAndSpeak(ttsEngine, request);
        }
    }

    /**
     * TTS播放静音
     *
     * @param duration    静音时长(毫秒ms)
     * @param ttsEngineId
     */
    public void silence(int duration, String ttsEngineId)  {
        rtpProcessor.setCallback(getCallback(ttsEngineId));
        int i = duration * 16;
        if (reSample != null && reSample.equals("downsample24kTo8k")) {
            i = i * 3;
        }
        byte[] silenceData = new byte[i];
        Arrays.fill(silenceData, (byte) 0x00);
        putAudioData(silenceData, silenceData.length);
        // 使用ByteBuf版本的结束标记
        rtpProcessor.putData(TTSConstant.TTS_END_FLAG.retainedDuplicate());
    }

    @Override
    public void close() {
        stop = true;
        rtpProcessor.stopRtpSender();
        ttsProcessor.ttsClose();
    }

    /**
     * 向音频处理器中添加数据
     *
     * @param pcmBuffer      音频数据
     * @param bytesRead
     */
    public void putAudioData(byte[] pcmBuffer, int bytesRead) {
        rtpProcessor.putData(pcmBuffer, bytesRead);
    }

    /**
     * 向音频处理器中添加ByteBuf数据
     *
     * @param pcmBuffer      音频数据ByteBuf
     */
    public void putAudioData(ByteBuf pcmBuffer) {
        rtpProcessor.putData(pcmBuffer);
    }

    /**
     * 中断当前TTS播放
     */
    public void interrupt() {
        if (rtpProcessor != null) {
            rtpProcessor.interrupt();
        }
        log.debug("TTS播放已中断");
    }

    public void stop() {
        stop = true;
    }
}
