package com.cfsl.easymrcp.mrcp;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.asr.AsrHandler;
import com.cfsl.easymrcp.tcp.MrcpEventWithCallback;
import com.cfsl.easymrcp.tts.TtsHandler;
import lombok.Getter;
import lombok.Setter;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * mrcp业务层面数据
 */
public class MrcpCallData {
    /**
     * pbx的通话呼叫uuid
     * 作为mrcp的通话唯一id
     */
    @Setter
    private String callId;

    /**
     * 是否正在tts
     * 由EasyMrcp内部进行语音打断
     */
    private AtomicBoolean speaking = new AtomicBoolean(false);

    /**
     * 是否可以打断
     * 某些tts可以设置为不可打断
     */
    @Getter
    private AtomicBoolean interruptEnable = new AtomicBoolean(true);

    @Getter
    @Setter
    AsrHandler asrHandler;

    /**
     * 使用asr引擎名称
     */
    @Setter
    @Getter
    private String asrEngineName;

    /**
     * 本次通话的ASR识别模式：dictation / transliterate。
     * 为空时由ProcessorCreator使用配置文件中的identifyPatterns。
     */
    @Setter
    @Getter
    private String asrPattern;

    /**
     * 本次通话的ASR附加功能，由EasyMrcp client在ClientConnect时传入，
     * 建立ASR处理器时写入AsrHandler，各厂商Processor自行解释。
     */
    @Setter
    @Getter
    private JSONObject asrOptions;

    @Getter
    @Setter
    TtsHandler ttsHandler;

    /**
     * 多次串行speak的队列
     */
    @Getter
    LinkedBlockingQueue<MrcpEventWithCallback> mrcpEventQueue = new LinkedBlockingQueue<>();

    /**
     * 使用tts引擎名称
     */
    @Setter
    @Getter
    private String ttsEngineName;

    /**
     * 使用tts声音名称
     */
    @Setter
    @Getter
    private String voice;

    /**
     * 是否实时推送asr识别结果
     */
    @Setter
    @Getter
    private Boolean pushAsrRealtimeResult;

    /**
     * sip等待easymrcp client连接
     */
    @Setter
    @Getter
    private CountDownLatch sipLatch;

    public void setSpeaking(Boolean speaking) {
        this.speaking.set(speaking);
    }

    public boolean isInterruptEnable() {
        return this.interruptEnable.get();
    }

    public void setInterruptEnable(Boolean interruptEnable) {
        this.interruptEnable.set(interruptEnable);
    }

    public boolean isSpeaking() {
        return speaking.get();
    }
}
