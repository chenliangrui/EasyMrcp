package com.cfsl.easymrcp.asr;

import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;

/**
 * 通话级 AsrOptions 的统一读取入口。
 *
 * <p>各厂商只保留自己的 key 常量和业务校验（如取值范围、候选值），
 * 缺失、空白、类型不匹配这些通用处理全部收敛到这里：读取失败时返回 null
 * 或调用方给定的默认值，并记录告警。这样同一个 key 在各厂商下的解析行为保持一致，
 * 也不会因为单条非法配置抛出异常。</p>
 */
@Slf4j
public final class AsrOptionReader {

    private final JSONObject options;
    private final String source;
    private final String callId;

    private AsrOptionReader(JSONObject options, String source, String callId) {
        this.options = options;
        this.source = source;
        this.callId = callId;
    }

    /**
     * @param options 通话级附加功能，可为 null
     * @param source  日志中的来源名称，如“豆包一句话识别”
     */
    public static AsrOptionReader of(JSONObject options, String source) {
        return new AsrOptionReader(options, source, null);
    }

    /**
     * @param callId 通话标识，仅用于日志定位
     */
    public static AsrOptionReader of(JSONObject options, String source, String callId) {
        return new AsrOptionReader(options, source, callId);
    }

    /**
     * 读取字符串，去除首尾空白；缺失、空白或类型不符时返回 null。
     */
    public String string(String key) {
        Object raw = rawValue(key);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String)) {
            warn(key, raw);
            return null;
        }
        String text = ((String) raw).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 读取字符串，无效时返回 fallback。
     */
    public String string(String key, String fallback) {
        String value = string(key);
        return value != null ? value : fallback;
    }

    /**
     * 读取布尔值，兼容 true/false 文本；缺失或无法识别时返回 null。
     */
    public Boolean bool(String key) {
        Object raw = rawValue(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof String) {
            String text = ((String) raw).trim();
            if ("true".equalsIgnoreCase(text)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(text)) {
                return Boolean.FALSE;
            }
        }
        warn(key, raw);
        return null;
    }

    /**
     * 读取布尔值，无效时返回 fallback。
     */
    public Boolean bool(String key, Boolean fallback) {
        Boolean value = bool(key);
        return value != null ? value : fallback;
    }

    /**
     * 读取数值，兼容可解析的数字文本；缺失或无法解析时返回 null。
     */
    public Double number(String key) {
        Object raw = rawValue(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        if (raw instanceof String) {
            String text = ((String) raw).trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                return Double.valueOf(text);
            } catch (NumberFormatException ignored) {
                // 落到下面的告警
            }
        }
        warn(key, raw);
        return null;
    }

    /**
     * 读取整数，小数按整数部分截断；缺失或无法解析时返回 null。
     */
    public Integer integer(String key) {
        Double value = number(key);
        return value == null ? null : value.intValue();
    }

    /**
     * 读取整数，无效时返回 fallback。
     */
    public Integer integer(String key, Integer fallback) {
        Integer value = integer(key);
        return value != null ? value : fallback;
    }

    private Object rawValue(String key) {
        if (options == null || !options.containsKey(key)) {
            return null;
        }
        return options.get(key);
    }

    private void warn(String key, Object value) {
        if (callId == null) {
            log.warn("{} 的AsrOptions参数不合法，已忽略: key={}, value={}", source, key, value);
        } else {
            log.warn("{} 的AsrOptions参数不合法，已忽略: key={}, value={}, callId={}", source, key, value, callId);
        }
    }
}
