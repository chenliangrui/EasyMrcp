package com.cfsl.easymrcp.asr.xfyun;

import com.cfsl.easymrcp.domain.AsrConfig;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

@Data
@Configuration
@ConfigurationProperties(prefix = "xfyun-asr")
@EqualsAndHashCode(callSuper = true)
@PropertySource(value = {"classpath:asr/xfyun-asr.properties", "file:asr/xfyun-asr.properties"}, ignoreResourceNotFound = true)
public class XfyunAsrConfig extends AsrConfig {
    // 地址与鉴权信息
    public String hostUrl;
    // 均到控制台-语音合成页面获取
    public String APPID;
    public String APISecret;
    public String APIKey;
    // 识别语言：zh_cn / en_us，留空按 zh_cn 处理
    public String language;
    // 方言/口音：必填，普通话为 mandarin，其他方言填控制台展示值
    public String accent;
    // 后端点静音，对应 business.vad_eos，可不配置
    public Integer vadEos;
    // 标点符号，对应 business.ptt，可不配置
    public Boolean ptt;
    // 数字规整，对应 business.nunum，可不配置
    public Boolean nunum;
    // 动态修正，对应 business.dwa=wpgs，仅中文普通话生效
    public Boolean dwa;
    // 繁体结果：zh-cn / zh-hk，仅中文生效
    public String rlang;
}