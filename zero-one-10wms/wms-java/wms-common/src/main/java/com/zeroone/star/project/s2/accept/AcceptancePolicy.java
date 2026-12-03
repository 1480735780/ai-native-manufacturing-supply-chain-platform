package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 场景 B 的确定性判定政策：主渠道、安全边际、温度规则与各渠道配置。
 *
 * <p>全部数值来自外部配置（{@code PolicyProvider} / {@code SAFETY_HARD}），本类不写死任何业务阈值。
 * 任何配置缺失都不抛异常、也不猜默认值，而是由引擎落 B-04（人工证据卡）。</p>
 */
public final class AcceptancePolicy {

    private final String mainChannel;
    private final BigDecimal safetyMargin;
    private final TemperatureRule temperatureRule;
    private final Map<String, ChannelRule> channels;
    private final boolean ambientRequiresTemperature;

    public AcceptancePolicy(String mainChannel, BigDecimal safetyMargin, TemperatureRule temperatureRule,
                            List<ChannelRule> channels, boolean ambientRequiresTemperature) {
        this.mainChannel = mainChannel;
        this.safetyMargin = Objects.requireNonNull(safetyMargin, "safetyMargin");
        this.temperatureRule = Objects.requireNonNull(temperatureRule, "temperatureRule");
        this.ambientRequiresTemperature = ambientRequiresTemperature;
        Map<String, ChannelRule> map = new LinkedHashMap<String, ChannelRule>();
        if (channels != null) {
            for (ChannelRule rule : channels) {
                map.put(rule.code(), rule);
            }
        }
        this.channels = Collections.unmodifiableMap(map);
    }

    public String mainChannel() {
        return mainChannel;
    }

    /** 品类安全边际 m（百分点换算成比例后传入，如 5% 传 0.05）。 */
    public BigDecimal safetyMargin() {
        return safetyMargin;
    }

    public TemperatureRule temperatureRule() {
        return temperatureRule;
    }

    /** 常温品是否也强制实测温度。 */
    public boolean ambientRequiresTemperature() {
        return ambientRequiresTemperature;
    }

    public ChannelRule channel(String code) {
        return code == null ? null : channels.get(code);
    }

    public List<ChannelRule> sellableChannels() {
        List<ChannelRule> result = new ArrayList<ChannelRule>();
        for (ChannelRule rule : channels.values()) {
            if (rule.sellable()) {
                result.add(rule);
            }
        }
        return result;
    }

    /**
     * 返回第一处缺失的配置名；配置完整时返回 null。
     *
     * <p>只检查「判定必需」的配置：主渠道本身、主渠道规则、以及所有可售渠道的门限与周转天数。</p>
     */
    public String firstMissingConfig() {
        if (mainChannel == null || mainChannel.trim().isEmpty()) {
            return "target_main_channel";
        }
        ChannelRule main = channel(mainChannel);
        if (main == null) {
            return "main_channel_rule:" + mainChannel;
        }
        if (!main.configured()) {
            return "main_channel_rule:" + mainChannel;
        }
        for (ChannelRule rule : sellableChannels()) {
            if (!rule.configured()) {
                return "channel_rule:" + rule.code();
            }
        }
        return null;
    }
}
