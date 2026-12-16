package com.cfsl.easymrcp.common;

import com.cfsl.easymrcp.asr.ASRConstant;
import com.cfsl.easymrcp.asr.AsrHandler;
import com.cfsl.easymrcp.asr.aliyunfunasr.AliyunFunasrConfig;
import com.cfsl.easymrcp.asr.aliyunfunasr.dictation.AliyunFunasrDictationProcessor;
import com.cfsl.easymrcp.asr.aliyunfunasr.transliterate.AliyunFunasrTransliterateProcessor;
import com.cfsl.easymrcp.asr.example.ExampleAsrConfig;
import com.cfsl.easymrcp.asr.example.ExampleAsrProcessor;
import com.cfsl.easymrcp.asr.funasr.FunAsrProcessor;
import com.cfsl.easymrcp.asr.funasr.FunasrConfig;
import com.cfsl.easymrcp.asr.tencentcloud.TxCloudAsrConfig;
import com.cfsl.easymrcp.asr.tencentcloud.TxCloudAsrProcessor;
import com.cfsl.easymrcp.asr.volcengine.VolcengineAsrConfig;
import com.cfsl.easymrcp.asr.volcengine.dictation.VolcengineDictationProcessor;
import com.cfsl.easymrcp.asr.volcengine.transliterate.VolcengineTransliterateProcessor;
import com.cfsl.easymrcp.asr.xfyun.XfyunAsrConfig;
import com.cfsl.easymrcp.asr.xfyun.dictation.XfyunDictationAsrProcessor;
import com.cfsl.easymrcp.asr.xfyun.transliterate.XfyunTransliterateAsrProcessor;
import com.cfsl.easymrcp.mrcp.MrcpManage;
import com.cfsl.easymrcp.rtp.RtpAsrProperties;
import com.cfsl.easymrcp.rtp.RtpManager;
import com.cfsl.easymrcp.tts.TtsEngine;
import com.cfsl.easymrcp.tts.TtsProcessor;
import com.cfsl.easymrcp.tts.aliyun.AliyunCosyVoiceEngine;
import com.cfsl.easymrcp.tts.aliyun.AliyunTtsConfig;
import com.cfsl.easymrcp.tts.example.ExampleTtsConfig;
import com.cfsl.easymrcp.tts.example.ExampleTtsProcessor;
import com.cfsl.easymrcp.tts.kokoro.KokoroConfig;
import com.cfsl.easymrcp.tts.kokoro.KokoroProcessor;
import com.cfsl.easymrcp.tts.TtsHandler;
import com.cfsl.easymrcp.tts.tencentcloud.TxCloudTtsConfig;
import com.cfsl.easymrcp.tts.tencentcloud.TxCloudTtsProcessor;
import com.cfsl.easymrcp.tts.xfyun.XfyunTtsConfig;
import com.cfsl.easymrcp.tts.xfyun.XfyunTtsProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;

/**
 * 根据配置决定加载某个asr或tts
 */
@Component
public class ProcessorCreator {
    private static final Logger log = LoggerFactory.getLogger(ProcessorCreator.class);
    private final ExecutorService executorService = Executors.newCachedThreadPool();
    @Value("${mrcp.asrMode}")
    String asrMode;
    @Value("${mrcp.ttsMode}")
    String ttsMode;
    
    @Autowired
    FunasrConfig funasrConfig;
    @Autowired
    AliyunFunasrConfig aliyunFunasrConfig;
    @Autowired
    AliyunTtsConfig aliyunTtsConfig;
    @Autowired
    KokoroConfig kokoroConfig;
    @Autowired
    XfyunAsrConfig xfyunAsrConfig;
    @Autowired
    ExampleAsrConfig exampleAsrConfig;
    @Autowired
    XfyunTtsConfig xfyunTtsConfig;
    @Autowired
    TxCloudAsrConfig txCloudAsrConfig;
    @Autowired
    VolcengineAsrConfig volcengineAsrConfig;
    @Autowired
    TxCloudTtsConfig txCloudTtsConfig;
    @Autowired
    ExampleTtsConfig exampleTtsConfig;
    @Autowired
    RtpManager rtpManager;
    @Autowired
    RtpAsrProperties rtpAsrProperties;
    @Autowired
    MrcpManage mrcpManage;

    /**
     * 按通话选择创建ASR处理器。
     *
     * @param selectedAsrMode    通话选择的ASR引擎标识
     * @param selectedAsrPattern 通话选择的识别模式：dictation / transliterate；
     *                           为空时使用对应厂商配置文件中的identifyPatterns
     */
    public AsrHandler getAsrHandler(String selectedAsrMode, String selectedAsrPattern) {
        String effectiveAsrMode = selectedAsrMode;
        if (effectiveAsrMode == null || effectiveAsrMode.trim().isEmpty()) {
            effectiveAsrMode = asrMode;
        }

        if (effectiveAsrMode == null || effectiveAsrMode.trim().isEmpty()) {
            throw new IllegalArgumentException("ASR mode is not configured");
        }

        effectiveAsrMode = effectiveAsrMode.trim();
        AsrHandler asrHandler = createAsrHandler(effectiveAsrMode, selectedAsrPattern);
        if (asrHandler == null) {
            throw new IllegalArgumentException("Unknown ASR mode: " + effectiveAsrMode);
        }

        asrHandler.setAsrEngine(effectiveAsrMode);
        asrHandler.setRtpManager(rtpManager);
        asrHandler.setReorderWindowPackets(rtpAsrProperties.getReorderWindowPackets());
        asrHandler.setMaxConsecutiveLossFill(rtpAsrProperties.getMaxConsecutiveLossFill());
        return asrHandler;
    }

    /**
     * 归一化通话级识别模式：只接受dictation/transliterate，
     * 未指定或不合法时回退对应厂商配置文件中的identifyPatterns。
     */
    private String resolvePattern(String selectedAsrPattern, String configPattern) {
        if (selectedAsrPattern != null && !selectedAsrPattern.trim().isEmpty()) {
            String normalized = selectedAsrPattern.trim();
            if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(normalized)
                    || ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE.equals(normalized)) {
                return normalized;
            }
            log.warn("通话指定的ASR识别模式不合法，回退配置默认值: AsrPattern={}, identifyPatterns={}",
                    normalized, configPattern);
        }
        if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(configPattern)) {
            return ASRConstant.IDENTIFY_PATTERNS_DICTATION;
        }
        if (ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE.equals(configPattern)) {
            return ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE;
        }
        log.warn("ASR配置的识别模式不合法，回退实时转写: identifyPatterns={}", configPattern);
        return ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE;
    }

    private AsrHandler createAsrHandler(String selectedAsrMode, String selectedAsrPattern) {
        switch (selectedAsrMode) {
            case EMConstant.FUNASR:
                // funasr只有单模式，通话级模式不生效，沿用配置
                FunAsrProcessor funAsrProcessor = new FunAsrProcessor(funasrConfig);
                funAsrProcessor.setConfig(funasrConfig, null);
                return funAsrProcessor;
            case EMConstant.ALIYUN_FUNASR:
                String aliyunFunasrPattern = resolvePattern(selectedAsrPattern, aliyunFunasrConfig.getIdentifyPatterns());
                if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(aliyunFunasrPattern)) {
                    AliyunFunasrDictationProcessor aliyunFunasrDictationProcessor =
                            new AliyunFunasrDictationProcessor(aliyunFunasrConfig);
                    aliyunFunasrDictationProcessor.setConfig(aliyunFunasrConfig, aliyunFunasrPattern);
                    return aliyunFunasrDictationProcessor;
                } else if (ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE.equals(aliyunFunasrPattern)) {
                    AliyunFunasrTransliterateProcessor aliyunFunasrTransliterateProcessor =
                            new AliyunFunasrTransliterateProcessor(aliyunFunasrConfig);
                    aliyunFunasrTransliterateProcessor.setConfig(aliyunFunasrConfig, aliyunFunasrPattern);
                    return aliyunFunasrTransliterateProcessor;
                }
                log.error("阿里云FunASR ASR不支持模式 {}", aliyunFunasrPattern);
                break;
            case EMConstant.XFYUN:
                String xfyunPattern = resolvePattern(selectedAsrPattern, xfyunAsrConfig.getIdentifyPatterns());
                if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(xfyunPattern)) {
                    XfyunDictationAsrProcessor xfyunDictationAsrProcessor = new XfyunDictationAsrProcessor(xfyunAsrConfig);
                    xfyunDictationAsrProcessor.setConfig(xfyunAsrConfig, xfyunPattern);
                    return xfyunDictationAsrProcessor;
                } else if (ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE.equals(xfyunPattern)) {
                    XfyunTransliterateAsrProcessor xfyunTransliterateAsrProcessor = new XfyunTransliterateAsrProcessor(xfyunAsrConfig);
                    xfyunTransliterateAsrProcessor.setConfig(xfyunAsrConfig, xfyunPattern);
                    return xfyunTransliterateAsrProcessor;
                }
                log.error("讯飞ASR不支持模式 {}", xfyunPattern);
                break;
            case EMConstant.TENCENT_CLOUD:
                // 腾讯云只支持一句话识别，忽略通话级模式，始终以配置的dictation为准
                if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(txCloudAsrConfig.getIdentifyPatterns())) {
                    TxCloudAsrProcessor txCloudProcessor = new TxCloudAsrProcessor(txCloudAsrConfig);
                    txCloudProcessor.setConfig(txCloudAsrConfig, null);
                    return txCloudProcessor;
                }
                break;
            case EMConstant.EXAMPLE_ASR:
                ExampleAsrProcessor exampleProcessor = new ExampleAsrProcessor(exampleAsrConfig);
                exampleProcessor.setConfig(exampleAsrConfig, null);
                return exampleProcessor;
            case EMConstant.VOLCENGINE:
                // 火山同时支持实时转写(transliterate)和一句话识别(dictation)，优先使用通话级模式
                String volcenginePattern = resolvePattern(selectedAsrPattern, volcengineAsrConfig.getIdentifyPatterns());
                if (ASRConstant.IDENTIFY_PATTERNS_DICTATION.equals(volcenginePattern)) {
                    VolcengineDictationProcessor volcengineDictationProcessor =
                            new VolcengineDictationProcessor(volcengineAsrConfig);
                    volcengineDictationProcessor.setConfig(volcengineAsrConfig, volcenginePattern);
                    return volcengineDictationProcessor;
                } else if (ASRConstant.IDENTIFY_PATTERNS_TRANSLITERATE.equals(volcenginePattern)) {
                    VolcengineTransliterateProcessor volcengineProcessor =
                            new VolcengineTransliterateProcessor(volcengineAsrConfig);
                    volcengineProcessor.setConfig(volcengineAsrConfig, volcenginePattern);
                    return volcengineProcessor;
                }
                log.error("火山引擎 ASR 不支持模式 {}", volcenginePattern);
                break;
        }
        return null;
    }

    public TtsHandler getTtsHandler() {
        return new TtsHandler();
    }

    /**
     * 懒加载tts引擎，没有参数则使用配置文件中的默认值
     * @param id uuid
     * @return tts处理器
     */
    public TtsProcessor getTtsProcessor(String id) {
        TtsHandler ttsHandler = mrcpManage.getTtsHandler(id);
        TtsProcessor ttsProcessor = new TtsProcessor(executorService);
        ttsProcessor.setTtsHandler(ttsHandler);
        return ttsProcessor;
    }

    /**
     * 设置与厂商对接的tts引擎
     *
     * @param id
     * @param ttsProcessor
     * @param pre   是否预加载
     * @return
     */
    public TtsEngine createTtsEngine(String id, TtsProcessor ttsProcessor, String pre, String ttsEngineId) {
        TtsHandler ttsHandler = mrcpManage.getTtsHandler(id);
        String ttsEngineName = mrcpManage.getTtsEngineName(id);
        String voice = mrcpManage.getVoice(id);
        if (ttsEngineName == null || ttsEngineName.isEmpty()) {
            ttsEngineName = ttsMode;
        }
        TtsEngine ttsEngine = null;
        switch (ttsEngineName) {
            case EMConstant.ALIYUN:
                ttsEngine = new AliyunCosyVoiceEngine(aliyunTtsConfig);
                ttsHandler.setSkipBytesInTheEndPacket(aliyunTtsConfig.getSkipBytesInTheEndPacket());
                break;
            case EMConstant.KOKORO:
                ttsEngine = new KokoroProcessor(kokoroConfig);
                ttsHandler.setReSample(kokoroConfig.getReSample());
                break;
            case EMConstant.XFYUN:
                ttsEngine = new XfyunTtsProcessor(xfyunTtsConfig);
                break;
            case EMConstant.TENCENT_CLOUD:
                ttsEngine = new TxCloudTtsProcessor(txCloudTtsConfig);
                ttsHandler.setReSample(txCloudTtsConfig.getReSample());
                break;
            case EMConstant.EXAMPLE_TTS:
                ttsEngine = new ExampleTtsProcessor(exampleTtsConfig);
                ttsHandler.setReSample(exampleTtsConfig.getReSample());
                break;
            default:
                throw new RuntimeException("Unknown TTS mode: " + ttsMode);
        }
        int ttsVersion = ttsHandler.newTtsVersion(pre);
        ttsEngine.setTtsVersion(ttsVersion);
        ttsProcessor.setTtsEngine(ttsEngineId, ttsEngine);
        ttsEngine.setTtsHandler(ttsHandler);
        if (voice != null && !voice.isEmpty()) {
            ttsEngine.setVoice(voice);
        }
        ttsEngine.setId(ttsEngineId);
        return ttsEngine;
    }
}
