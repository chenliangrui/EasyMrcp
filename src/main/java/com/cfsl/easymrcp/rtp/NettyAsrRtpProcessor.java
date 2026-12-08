package com.cfsl.easymrcp.rtp;

import com.cfsl.easymrcp.asr.ASRConstant;
import com.cfsl.easymrcp.common.EMConstant;
import com.cfsl.easymrcp.mrcp.Callback;
import com.cfsl.easymrcp.utils.ReSample;
import com.cfsl.easymrcp.utils.SipUtils;
import com.cfsl.easymrcp.vad.VadHandle;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Consumer;

/**
 * ASR RTP音频处理器
 * 负责接收和处理ASR的RTP音频数据，支持G.711和L16输入，并保留VAD检测和音频缓存能力
 */
@Slf4j
public class NettyAsrRtpProcessor extends ChannelInitializer<DatagramChannel> {
    private static final int DEFAULT_REORDER_WINDOW_PACKETS = 2;
    private static final int DEFAULT_MAX_CONSECUTIVE_LOSS_FILL = 3;

    @Setter
    private String reSample;
    @Setter
    private VadHandle vadHandle;
    @Setter
    private String identifyPatterns;

    @Setter
    Consumer<byte[]> receive;
    @Setter
    Callback reCreate;
    @Setter
    Callback sendEof;
    private final int mediaType;
    private final int frameBytes;
    @Setter
    // PauseDetectSpeech、ResumeDetectSpeech控制是否接收网络的语音数据
    private boolean run = true;

    private final long timestampStep;
    private final int reorderWindowPackets;
    private final int maxConsecutiveLossFill;
    private InboundRtpReorderBuffer reorderBuffer;

    // 音频缓冲区，在构造时创建
    private NettyAudioRingBuffer ringBuffer;
    private final int SEND_CHUNK_SIZE = 2048;
    private volatile boolean isReconnecting = false;
    // 防止出现vad结束时asr还没连接成功而导致无法发送eof问题
    private volatile boolean connectedAndSendRemain = false;

    public NettyAsrRtpProcessor(int mediaType, int frameBytes, int sendIntervalMs) {
        this(mediaType, frameBytes, sendIntervalMs, DEFAULT_REORDER_WINDOW_PACKETS, DEFAULT_MAX_CONSECUTIVE_LOSS_FILL);
    }

    public NettyAsrRtpProcessor(int mediaType,
                                int frameBytes,
                                int sendIntervalMs,
                                int reorderWindowPackets,
                                int maxConsecutiveLossFill) {
        if (frameBytes < 0) {
            throw new IllegalArgumentException("frameBytes must be non-negative");
        }
        if (sendIntervalMs < 0) {
            throw new IllegalArgumentException("sendIntervalMs must be non-negative");
        }
        if (reorderWindowPackets < 0) {
            throw new IllegalArgumentException("reorderWindowPackets must be non-negative");
        }
        if (maxConsecutiveLossFill < 0) {
            throw new IllegalArgumentException("maxConsecutiveLossFill must be non-negative");
        }
        this.mediaType = mediaType;
        this.frameBytes = frameBytes;
        this.timestampStep = EMConstant.VOIP_SAMPLE_RATE * (long) sendIntervalMs / 1000L;
        this.reorderWindowPackets = reorderWindowPackets;
        this.maxConsecutiveLossFill = maxConsecutiveLossFill;
        this.reorderBuffer = createReorderBuffer();
    }

    public void setRun(boolean run) {
        boolean wasRunning = this.run;
        this.run = run;
        if (wasRunning && !run) {
            clearReorderRuntimeState();
        }
    }

    /**
     * 初始化音频缓冲区
     */
    public void initializeBuffer(ByteBufAllocator allocator) {
        if (ringBuffer == null) {
            int sampleRate = "upsample8kTo16k".equals(reSample) ? 16000 : 8000;
            // 固定3秒缓冲容量
            ringBuffer = new NettyAudioRingBuffer(allocator, sampleRate);
            log.info("初始化音频缓冲区，采样率: {}Hz, 固定缓冲: 3秒", sampleRate);
        }
    }

    private InboundRtpReorderBuffer createReorderBuffer() {
        return new InboundRtpReorderBuffer(
                mediaType, frameBytes, reorderWindowPackets, maxConsecutiveLossFill, timestampStep);
    }

    /**
     * pause/close 时清掉当前重排窗口。
     * 恢复后只处理新的 RTP 包，不继续吐出暂停前残留的数据。
     */
    private void clearReorderRuntimeState() {
        if (reorderBuffer != null && reorderBuffer.getBufferedPacketCount() > 0) {
            log.info("清空RTP重排窗口缓存: bufferedPackets={}", reorderBuffer.getBufferedPacketCount());
        }
        reorderBuffer = createReorderBuffer();
    }

    /**
     * 收到一个 RTP 包后，直接把本次可释放的包解码并交给 consumer，避免在热路径上再攒一层 PCM list。
     */
    private void processIncomingPacket(RtpPacket packet, ByteBufAllocator allocator, Consumer<ByteBuf> consumer) {
        if (!run) {
            return;
        }
        reorderBuffer.offer(packet, decodedPacket -> {
            ByteBuf pcm = decodePayload(decodedPacket.payloadView(), allocator);
            if (pcm == null) {
                return;
            }
            if (pcm.readableBytes() == 0) {
                pcm.release();
                return;
            }
            consumer.accept(pcm);
        });
    }

    /**
     * 处理接收到的RTP数据，按协商编码返回PCM数据
     */
    private ByteBuf decodePayload(byte[] payload, ByteBufAllocator allocator) {
        try {
            byte[] pcmData;

            if (mediaType == AudioCodecUtil.PT_PCMA || mediaType == AudioCodecUtil.PT_PCMU) {
                pcmData = AudioCodecUtil.decode(payload, mediaType);
            } else {
                // L16使用网络字节序（大端），Java处理通常使用小端序
                pcmData = convertL16Endianness(payload);
            }

            if (reSample != null && reSample.equals("upsample8kTo16k")) {
                pcmData = ReSample.resampleFrame(pcmData);
            }

            return allocator.buffer(pcmData.length).writeBytes(pcmData);
        } catch (Exception e) {
            log.error("处理RTP数据包异常", e);
            return null;
        }
    }

    /**
     * 转换L16音频数据的字节序
     * RTP传输的L16是大端序，Java处理通常使用小端序
     */
    private byte[] convertL16Endianness(byte[] data) {
        byte[] result = new byte[data.length];
        for (int i = 0; i < data.length; i += 2) {
            if (i + 1 < data.length) {
                result[i] = data[i + 1];
                result[i + 1] = data[i];
            }
        }
        return result;
    }

    /**
     * 业务处理Handler，直接处理PCM数据
     */
    private class AsrBusinessHandler extends SimpleChannelInboundHandler<ByteBuf> {
        // VAD检测需要的环形缓冲区（固定容量，防止内存泄漏）
        private NettyAudioRingBuffer vadBuffer;
        private int vadFrameSizeBytes;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            try {
                // 确保缓冲区已初始化
                if (ringBuffer == null) {
                    initializeBuffer(ctx.alloc());
                }

                // 初始化VAD缓冲区（环形缓冲区，固定容量）
                if (vadBuffer == null) {
                    // 与Silero VAD单窗对齐：8k=256样本(32ms)=512字节，16k=512样本(32ms)=1024字节。
                    // 聚合帧大于单窗时，模型只读取每帧前256/512样本，其余音频会被丢弃
                    vadFrameSizeBytes = "upsample8kTo16k".equals(reSample) ? 1024 : 512;
                    // VAD缓冲区容量：能容纳2-3个VAD帧，防止数据积压
                    vadBuffer = new NettyAudioRingBuffer(ctx.alloc(), vadFrameSizeBytes * 3, false);
                    log.debug("初始化VAD环形缓冲区，容量: {}字节", vadFrameSizeBytes * 3);
                }

                if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(identifyPatterns)) {
                    handleVadMode(ctx, msg);
                } else {
                    // 非VAD模式，直接发送
                    sendAudioData(msg);
                }
            } catch (Exception e) {
                log.error("处理PCM数据异常", e);
            }
        }

        /**
         * 处理VAD模式，使用按采样率换算后的聚合帧进行VAD检测。
         * 依靠PCM接收节奏驱动VAD检测，每次只处理一个帧
         */
        private void handleVadMode(ChannelHandlerContext ctx, ByteBuf msg) {
            // 所有音频数据都先写入主缓冲区
            ringBuffer.write(msg);

            // 将数据添加到VAD环形缓冲区（自动覆盖旧数据，防止内存泄漏）
            vadBuffer.write(msg);

            // 只处理一个VAD帧，保持与PCM接收的自然节奏
            if (vadBuffer.getSize() >= vadFrameSizeBytes) {
                // 读取一个聚合音频帧。8k 保持 2048 字节，16k 对应放大到 4096 字节。
                ByteBuf vadFrameBuf = vadBuffer.read(vadFrameSizeBytes);
                byte[] vadFrame = new byte[vadFrameSizeBytes];
                vadFrameBuf.readBytes(vadFrame);
                vadFrameBuf.release();

                // 进行VAD检测
                boolean isSpeakingBefore = vadHandle.getIsSpeaking();
                vadHandle.receivePcm(vadFrame);
                boolean isSpeakingNow = vadHandle.getIsSpeaking();

                // 处理VAD状态变化
                if (isSpeakingNow) {
                    if (!isSpeakingBefore && !isReconnecting) {
                        // 语音开始，移动读指针到500ms前，然后异步连接ASR
                        log.debug("VAD检测到语音开始，移动读指针到500ms前");
                        ringBuffer.moveReadPointerBack(500);
                        asyncReconnectAsr();
                    }

                    // 语音期间，如果不在连接中则发送数据
                    if (!isReconnecting) {
                        sendBufferedAudio();
                    }
                } else if (isSpeakingBefore) {
                    log.debug("VAD检测到语音结束");
                    if (isReconnecting) {
                        connectedAndSendRemain = true;
                    } else {
                        // 语音结束，发送所有剩余数据
                        sendRemainingAudio();
                        sendEof.execute();
                    }
                }
            }
        }

        /**
         * 异步连接ASR
         */
        private void asyncReconnectAsr() {
            isReconnecting = true;
            SipUtils.executeTask(() -> {
                try {
                    log.info("开始ASR连接...");
                    reCreate.execute();
                    log.info("ASR连接成功，准备发送缓存音频");
                    // 连接成功，标记为非连接状态，后续音频处理会自动发送缓存数据
                    isReconnecting = false;
                    if (connectedAndSendRemain) {
                        sendRemainingAudio();
                        sendEof.execute();
                        connectedAndSendRemain = false;
                    }
                } catch (Exception e) {
                    log.error("ASR连接失败", e);
                    ringBuffer.clear();
                    isReconnecting = false;
                }
            });
        }

        /**
         * 发送缓冲区中的音频数据（每次只发送一个块，保持时间间隔）
         */
        private void sendBufferedAudio() {
            // 只发送一个块，通过接收PCM的节奏来驱动发送时序
            if (ringBuffer.getSize() >= SEND_CHUNK_SIZE) {
                ByteBuf chunk = ringBuffer.read(SEND_CHUNK_SIZE);
                if (chunk.readableBytes() > 0) {
                    sendAudioData(chunk);
                }
                chunk.release();
            }
        }

        /**
         * 发送所有剩余的音频数据（语音结束时调用）
         */
        private void sendRemainingAudio() {
            // 语音结束时，发送所有剩余数据
            ByteBuf remaining = ringBuffer.readAll();
            if (remaining.readableBytes() > 0) {
                log.debug("发送剩余音频数据: {}字节", remaining.readableBytes());
                // 按块发送剩余数据
                int offset = 0;
                int totalSize = remaining.readableBytes();
                while (offset < totalSize) {
                    int chunkSize = Math.min(SEND_CHUNK_SIZE, totalSize - offset);
                    ByteBuf chunk = remaining.retainedSlice(offset, chunkSize);
                    sendAudioData(chunk);
                    chunk.release();
                    offset += chunkSize;
                }
            }
            remaining.release();
            ringBuffer.clear();
        }

        /**
         * 发送音频数据
         */
        private void sendAudioData(ByteBuf audioBuf) {
            byte[] audioBytes = new byte[audioBuf.readableBytes()];
            audioBuf.getBytes(audioBuf.readerIndex(), audioBytes);
            receive.accept(audioBytes);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
            if (ringBuffer != null) {
                log.debug("释放音频缓冲区: {}", ringBuffer.getStatusInfo());
                ringBuffer.release();
            }
            if (vadBuffer != null) {
                log.debug("释放VAD环形缓冲区: {}", vadBuffer.getStatusInfo());
                vadBuffer.release();
            }
            super.handlerRemoved(ctx);
        }
    }

    @Override
    protected void initChannel(DatagramChannel ch) {
        ChannelPipeline pipeline = ch.pipeline();
        // RTP处理器
        pipeline.addLast("rtpHandler", new SimpleChannelInboundHandler<DatagramPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                if (run) {
                    RtpPacket packet = RtpPacket.parse(msg.content());
                    processIncomingPacket(packet, ctx.alloc(), buffer -> {
                        if (run && buffer.readableBytes() > 0) {
                            ctx.fireChannelRead(buffer);
                        } else {
                            buffer.release();
                        }
                    });
                }
            }

            /**
             * 通道关闭或移除时同步清理当前窗口，避免旧窗口状态泄漏到下一次会话。
             */
            private void cleanupReorderState() {
                clearReorderRuntimeState();
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                cleanupReorderState();
                super.channelInactive(ctx);
            }

            @Override
            public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
                cleanupReorderState();
                super.handlerRemoved(ctx);
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                log.error("RTP通道异常", cause);
            }
        });
        pipeline.addLast("asrBusinessHandler", new AsrBusinessHandler());
    }
}
