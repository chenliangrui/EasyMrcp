package com.cfsl.easymrcp.tts.scheduler;

import com.cfsl.easymrcp.mrcp.TtsCallback;
import com.cfsl.easymrcp.rtp.NettyAudioRingBuffer;
import com.cfsl.easymrcp.rtp.NettyRtpSender;
import com.cfsl.easymrcp.tts.NettyTtsRtpProcessor;
import com.cfsl.easymrcp.tts.TTSConstant;
import com.cfsl.easymrcp.utils.SipUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.function.Consumer;

/**
 * RTP 发送任务的具体实现。
 *
 * <p>该类封装单个会话的发送状态，包括：
 * <ul>
 *     <li>output ring buffer 读取</li>
 *     <li>按 frameBytes 取帧 / 补帧</li>
 *     <li>END / INTERRUPT 标记识别与替换</li>
 *     <li>空缓冲时持续补静音</li>
 *     <li>completed / interrupt 回调</li>
 * </ul>
 *
 * <p>它不负责选择在哪个线程运行，只负责“单轮发送一次”的语义。
 */
@Slf4j
final class RtpSendTask extends AbstractRtpSendTask {
    private final NettyTtsRtpProcessor processor;
    private final NettyAudioRingBuffer buffer;
    private final NettyRtpSender sender;
    private final Consumer<String> callback;
    private final int frameBytes;
    private final long taskIntervalNanos;
    /** 当前任务自己的静音帧，避免每轮发送都重复构造。 */
    private final ByteBuf silenceData;
    /** 当前任务下一次允许发送的时间点。 */
    private long nextSendTimeNanos = 0L;

    /** 当前这一段连续补空档的帧数，0 表示没有断供。 */
    private long underrunRun = 0L;
    /** 本句累计补空档帧数。 */
    private long underrunInSentence = 0L;
    /** 本句最长连续补空档帧数。 */
    private long maxUnderrunRun = 0L;
    /** 本次会话累计补空档帧数。 */
    private long underrunTotal = 0L;

    RtpSendTask(String taskId, NettyTtsRtpProcessor processor, Consumer<String> callback) {
        super(taskId);
        this.processor = processor;
        this.buffer = processor.getOutputRingBuffer();
        this.sender = processor.getSender();
        this.callback = callback;
        this.frameBytes = processor.getFrameBytes();
        this.taskIntervalNanos = processor.getSendIntervalMs() * 1_000_000L;
        this.silenceData = ByteBufAllocator.DEFAULT.buffer(frameBytes);
        byte[] silenceBytes = new byte[frameBytes];
        Arrays.fill(silenceBytes, TTSConstant.TTS_SILENCE_BYTE);
        this.silenceData.writeBytes(silenceBytes);
    }

    /**
     * 单轮发送逻辑参考 V3 版本共享发送调度：
     * 每轮只发送一帧，不足一帧时补静音，结束/中断标记替换为静音并异步回调结果。
     * 实际发送节拍由会话级 sendIntervalMs 控制。
     */
    @Override
    void doSendOnce(long nowNanos) {
        if (isCanceled()) {
            return;
        }
        if (nextSendTimeNanos == 0L) {
            nextSendTimeNanos = nowNanos;
        }
        if (nowNanos < nextSendTimeNanos) {
            return;
        }

        int dataSize = buffer.getSize();
        if (dataSize >= frameBytes) {
            ByteBuf frame = buffer.read(frameBytes);
            int result = checkMarker(frame);
            sender.sendFrame(frame);
            frame.release();
            afterDataSent();
            handleResult(result);
            nextSendTimeNanos += taskIntervalNanos;
        } else if (dataSize > 0) {
            ByteBuf frame = buffer.read(dataSize);
            int result = checkMarker(frame);
            ByteBuf fullFrame = fillToFullFrame(frame, frameBytes);
            sender.sendFrame(fullFrame);
            frame.release();
            fullFrame.release();
            afterDataSent();
            handleResult(result);
            nextSendTimeNanos += taskIntervalNanos;
        } else {
            handleUnderrun();
            sender.sendFrame(silenceData);
            nextSendTimeNanos += taskIntervalNanos;
        }
    }

    /**
     * 输出缓冲断供，本帧只能补静音。
     *
     * <p>只在“本句正在播放”时计数，避免句与句之间的正常空闲把统计冲淡。
     * 日志里带上“距上次收到 TTS 音频多少毫秒”，用于区分是上游（TTS 厂商流）没给数据，
     * 还是数据已经在本地缓冲里但没被搬运/发送出去。
     */
    private void handleUnderrun() {
        if (!processor.isSentenceInFlight()) {
            return;
        }
        underrunRun++;
        underrunInSentence++;
        underrunTotal++;
        if (underrunRun > maxUnderrunRun) {
            maxUnderrunRun = underrunRun;
        }
        if (underrunRun == 1L || underrunRun % 10L == 0L) {
            long lastArrived = processor.getLastDataArrivedNanos();
            long gapMs = lastArrived == 0L ? -1L : (System.nanoTime() - lastArrived) / 1_000_000L;
            log.warn("[TTS-UNDERRUN] {} 补空档第{}帧 | 距上次收到TTS音频={}ms | 输出缓冲={}B | 输入缓冲={}B | 本句累计={}帧 | 会话累计={}帧",
                    processor.getTag(), underrunRun, gapMs, buffer.getSize(),
                    processor.getInputRingBuffer().getSize(), underrunInSentence, underrunTotal);
        }
    }

    /** 本帧确实发的是音频数据；若刚从断供中恢复，打一条汇总便于看断供长度。 */
    private void afterDataSent() {
        if (underrunRun == 0L) {
            return;
        }
        log.info("[TTS-UNDERRUN-END] {} 连续补空档{}帧({}ms) | 本句累计={}帧 | 本句最大连续={}帧 | 会话累计={}帧",
                processor.getTag(), underrunRun, underrunRun * processor.getSendIntervalMs(),
                underrunInSentence, maxUnderrunRun, underrunTotal);
        underrunRun = 0L;
    }

    /**
     * 检查帧尾的 END / INTERRUPT 标记，并把标记字节替换成静音，避免发出控制字节噪音。
     */
    private int checkMarker(ByteBuf frame) {
        int readable = frame.readableBytes();
        if (readable < 2) {
            return 0;
        }

        byte last1 = frame.getByte(readable - 2);
        byte last2 = frame.getByte(readable - 1);

        int result = 0;
        if (last1 == TTSConstant.TTS_END_BYTE && last2 == TTSConstant.TTS_END_BYTE) {
            result = 1;
        } else if (last1 == TTSConstant.TTS_INTERRUPT_BYTE && last2 == TTSConstant.TTS_INTERRUPT_BYTE) {
            result = 2;
        }

        if (result != 0) {
            frame.setByte(readable - 2, TTSConstant.TTS_SILENCE_BYTE);
            frame.setByte(readable - 1, TTSConstant.TTS_SILENCE_BYTE);
        }
        return result;
    }

    /**
     * 不足一帧时补静音到完整帧长度，保持 RTP 发送节拍稳定。
     */
    private ByteBuf fillToFullFrame(ByteBuf frame, int fullFrameSize) {
        int actualSize = frame.readableBytes();
        int fillSize = fullFrameSize - actualSize;

        ByteBuf fullFrame = frame.alloc().buffer(fullFrameSize);
        fullFrame.writeBytes(frame);
        if (fillSize > 0) {
            byte[] silenceBytes = new byte[fillSize];
            Arrays.fill(silenceBytes, TTSConstant.TTS_SILENCE_BYTE);
            fullFrame.writeBytes(silenceBytes);
        }
        return fullFrame;
    }

    /**
     * END / INTERRUPT 结果通过异步回调回传上层业务。
     */
    private void handleResult(int result) {
        if (result == 1) {
            logSentenceSummary("completed");
            SipUtils.executeTask(() -> callback.accept("completed"));
        } else if (result == 2) {
            logSentenceSummary("interrupt");
            // 打断标记在消费时同步取走旧任务回调，再异步通知；避免新 Speak 覆盖 callback 后误报新任务。
            TtsCallback interruptCallback = processor.takePendingInterruptCallback();
            if (interruptCallback != null) {
                SipUtils.executeTask(() -> interruptCallback.apply("interrupt"));
            } else {
                SipUtils.executeTask(() -> callback.accept("interrupt"));
            }
        }
    }

    /**
     * 一句播完（或被中断）时汇总本句断供情况，并清除“播放中”标记。
     *
     * <p>这句汇总就是判断“到底有没有插入静音帧”的直接依据：
     * 补空档帧数 &gt; 0 说明确实往对端插了静音（G.711 下是 0x00，听感为咔哒/杂音）。
     */
    private void logSentenceSummary(String reason) {
        processor.markSentenceEnd();
        if (underrunInSentence > 0L) {
            log.warn("[TTS-UNDERRUN-SUM] {} 本句结束({})：补空档{}帧({}ms)，最长连续{}帧({}ms)，会话累计{}帧",
                    processor.getTag(), reason,
                    underrunInSentence, underrunInSentence * processor.getSendIntervalMs(),
                    maxUnderrunRun, maxUnderrunRun * processor.getSendIntervalMs(),
                    underrunTotal);
        } else {
            log.info("[TTS-UNDERRUN-SUM] {} 本句结束({})：无补空档，会话累计{}帧",
                    processor.getTag(), reason, underrunTotal);
        }
        underrunRun = 0L;
        underrunInSentence = 0L;
        maxUnderrunRun = 0L;
    }

    @Override
    void release() {
        silenceData.release();
    }
}
