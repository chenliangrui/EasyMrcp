package com.cfsl.easymrcp.vad;

import ai.onnxruntime.OrtException;
import com.cfsl.easymrcp.utils.SipUtils;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 新版VAD处理器，使用vadNew包中的SlieroVadDetector实现
 * 支持能量阈值过滤，提高VAD检测准确性
 *
 * @author VvvvvGH
 */
@Slf4j
public class VadHandle {
    private static final String MODEL_PATH = "silero_vad.onnx";
    private static final float START_THRESHOLD = 0.4f;
    private static final float END_THRESHOLD = 0.8f;
    // Speech-Complete-Timeout默认使用300毫秒
    private static final int DEFAULT_MIN_SILENCE_DURATION_MS = 300;
    private static final int SPEECH_PAD_MS = 500;
    // 能量阈值最小下限：energyThreshold不会低于该值。
    // 最终能量判断是当前帧 rmsEnergy >= energyThreshold。
    private static final float MIN_ENERGY_THRESHOLD_FLOOR = 0.01f;
    // 动态能量阈值倍数：energyThreshold = max(MIN_ENERGY_THRESHOLD_FLOOR, noiseFloorEnergy * ENERGY_THRESHOLD_MULTIPLIER)。
    // noiseFloorEnergy是根据未触发说话状态下的历史rmsEnergy平滑估计出来的背景底噪。
    private static final float ENERGY_THRESHOLD_MULTIPLIER = 1.4f;

    private final int sampleRate;
    // 本次通话的静音超时时长（毫秒），每通电话独立，互不影响
    private volatile int minSilenceDurationMs;
    private SlieroVadDetector vadDetector;
    @Getter
    private Boolean isSpeaking = false;
    // 日志标识（callId），用于把 VAD 日志与某通电话对应起来
    private String tag;

    public VadHandle(int sampleRate) {
        this(sampleRate, null);
    }

    /**
     * 使用指定的静音超时时长初始化VAD
     *
     * @param speechCompleteTimeoutMs Speech-Complete-Timeout参数值（毫秒）
     */
    public VadHandle(int sampleRate, Long speechCompleteTimeoutMs) {
        this.sampleRate = sampleRate;
        if (speechCompleteTimeoutMs != null && speechCompleteTimeoutMs > 0) {
            this.minSilenceDurationMs = speechCompleteTimeoutMs.intValue();
            log.info("Using custom Speech-Complete-Timeout value for VAD: {} ms", minSilenceDurationMs);
        } else {
            this.minSilenceDurationMs = DEFAULT_MIN_SILENCE_DURATION_MS;
            log.info("Using default Speech-Complete-Timeout value for VAD: {} ms", minSilenceDurationMs);
        }
        initVad();
    }

    /**
     * 注入通话标识（callId），并同步给底层VAD检测器用于日志输出
     */
    public void setTag(String tag) {
        this.tag = tag;
        if (vadDetector != null) {
            vadDetector.setTag(tag);
        }
    }

    /**
     * 日志标识，未注入时返回占位符，避免日志出现 null
     */
    public String getTag() {
        return tag == null ? "-" : tag;
    }

    /**
     * 设置Speech-Complete-Timeout参数
     * 支持在VAD初始化后动态更新静音超时时长，无需重建检测器
     *
     * @param speechCompleteTimeoutMs 静音超时时长（毫秒）
     */
    public void setSpeechCompleteTimeout(Long speechCompleteTimeoutMs) {
        if (speechCompleteTimeoutMs == null || speechCompleteTimeoutMs <= 0) {
            return;
        }
        int newTimeout = speechCompleteTimeoutMs.intValue();
        if (newTimeout == minSilenceDurationMs) {
            return;
        }
        this.minSilenceDurationMs = newTimeout;
        if (vadDetector != null) {
            vadDetector.setMinSilenceDurationMs(newTimeout);
        }
        log.info("Updated Speech-Complete-Timeout for VAD dynamically: {} ms", newTimeout);
    }

    private void initVad() {
        try {
            String modePath = resolveModelPath();
            vadDetector = new SlieroVadDetector(
                    modePath,
                    START_THRESHOLD,
                    END_THRESHOLD,
                    sampleRate,
                    minSilenceDurationMs,
                    SPEECH_PAD_MS,
                    MIN_ENERGY_THRESHOLD_FLOOR,
                    ENERGY_THRESHOLD_MULTIPLIER
            );
            log.info("VadHandleNew initialized with MIN_SILENCE_DURATION_MS: {} ms, MIN_ENERGY_THRESHOLD_FLOOR: {}, MULTIPLIER: {}",
                    minSilenceDurationMs, MIN_ENERGY_THRESHOLD_FLOOR, ENERGY_THRESHOLD_MULTIPLIER);
        } catch (OrtException e) {
            log.error("Error initializing the VAD detector: {}", e.getMessage(), e);
        }
    }

    /**
     * 解析模型文件路径
     */
    private String resolveModelPath() {
        String path = System.getProperty("user.dir");
        File file = new File(path + File.separator + "src" + File.separator + "main" +
                File.separator + "resources" + File.separator + MODEL_PATH);

        if (!file.exists()) {
            // 尝试在当前目录查找
            return path + File.separator + MODEL_PATH;
        } else {
            return file.getAbsolutePath();
        }
    }

    /**
     * 接收PCM音频数据并进行VAD检测
     *
     * @param pcmData PCM音频数据（16位，单声道）
     */
    public void receivePcm(byte[] pcmData) {
        try {
            Map<String, Double> detectResult = vadDetector.apply(pcmData, true);

            if (detectResult != null && !detectResult.isEmpty()) {
                if (detectResult.containsKey("start")) {
                    isSpeaking = true;
                    log.debug("VAD detected speech start at {}s, probability: {}, energy: {}",
                            detectResult.get("start"),
                            detectResult.get("probability"),
                            detectResult.get("energy"));
                } else if (detectResult.containsKey("end")) {
                    isSpeaking = false;
                    log.debug("VAD detected speech end at {}s, probability: {}, energy: {}",
                            detectResult.get("end"),
                            detectResult.get("probability"),
                            detectResult.get("energy"));
                }
            }
        } catch (Exception e) {
            log.error("Error applying VAD detector: {}", e.getMessage(), e);
        }
    }

    /**
     * 延时释放VAD资源，防止出现onnxruntime原生空指针错误从而导致jvm崩溃
     */
    public void release() {
        SipUtils.wheelTimer.newTimeout(timeout -> {
            SipUtils.executeTask(() -> {
                try {
                    if (vadDetector != null) {
                        log.debug("VadHandleNew released");
                        vadDetector.close();
                    }
                } catch (OrtException e) {
                    log.error("Error closing VAD detector: {}", e.getMessage(), e);
                }
            });
        }, 2000, TimeUnit.MILLISECONDS);
    }
}
