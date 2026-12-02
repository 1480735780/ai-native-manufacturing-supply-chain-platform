package com.zeroone.star.outgoodsmanage.s1.exec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link S1M3Properties} 的逐动作放行语义（不连库、不起容器）。
 *
 * <p>
 * 这一层要证明的不是「默认关闭」——那是 {@code writeEnabled=false} 早就有的事——而是
 * <b>总闸打开之后仍然关着</b>：设计文档 D8 要求按动作级独立控，而总开关是一把开所有动作的闸。
 * 下面每个用例都在问同一个问题：只满足其中一个条件时，这个动作能不能写？
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1M3PropertiesTest {

    private static final String ACTION = S1OutsourceCallService.ACTION_CODE;

    @Test
    @DisplayName("两个闸都关：任何动作都不 live，描述指出是总开关关了")
    void bothSwitchesClosed() {
        S1M3Properties properties = new S1M3Properties();

        assertFalse(properties.isLiveAllowed(ACTION));
        assertEquals("dry_run（s1.m3.write-enabled=false）", properties.describeMode(ACTION));
    }

    @Test
    @DisplayName("只开总闸：动作未登记仍然 dry_run，描述指出是白名单没登记")
    void globalSwitchAloneIsNotEnough() {
        S1M3Properties properties = new S1M3Properties();
        properties.setWriteEnabled(true);

        assertFalse(properties.isLiveAllowed(ACTION));
        assertTrue(properties.describeMode(ACTION).contains("未登记在 s1.m3.enabled-actions"));
    }

    @Test
    @DisplayName("只登记动作：总闸没开仍然 dry_run")
    void allowListAloneIsNotEnough() {
        S1M3Properties properties = new S1M3Properties();
        properties.setEnabledActions(Collections.singletonList(ACTION));

        assertFalse(properties.isLiveAllowed(ACTION));
        assertTrue(properties.describeMode(ACTION).contains("write-enabled=false"));
    }

    @Test
    @DisplayName("两个闸都满足：这个动作 live，描述为 live")
    void bothSwitchesOpen() {
        S1M3Properties properties = liveFor(ACTION);

        assertTrue(properties.isLiveAllowed(ACTION));
        assertEquals("live", properties.describeMode(ACTION));
    }

    @Test
    @DisplayName("白名单是逐动作的：登记了 OUTSOURCE_CALL 不等于放行别的动作")
    void allowListIsPerAction() {
        S1M3Properties properties = liveFor(ACTION);

        assertFalse(properties.isLiveAllowed("GRAY_HOLD"));
        assertTrue(properties.describeMode("GRAY_HOLD").contains("GRAY_HOLD"));
    }

    @Test
    @DisplayName("动作码大小写与首尾空白不敏感，登记项同理")
    void actionCodeMatchingIsLenient() {
        S1M3Properties properties = new S1M3Properties();
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(" " + ACTION.toLowerCase() + " "));

        assertTrue(properties.isLiveAllowed(" " + ACTION + " "));
        assertTrue(properties.isLiveAllowed(ACTION.toLowerCase()));
    }

    @Test
    @DisplayName("空码与空白码一律不放行（默认拒绝），description 也不假装放行")
    void blankActionCodeIsNeverLive() {
        S1M3Properties properties = liveFor(ACTION);
        properties.setEnabledActions(Collections.singletonList(""));

        assertFalse(properties.isLiveAllowed(null));
        assertFalse(properties.isLiveAllowed(""));
        assertFalse(properties.isLiveAllowed("   "));
    }

    @Test
    @DisplayName("setEnabledActions(null) 回到空列表，不抛异常")
    void nullAllowListFallsBackToEmpty() {
        S1M3Properties properties = liveFor(ACTION);

        properties.setEnabledActions(null);

        assertNotNull(properties.getEnabledActions());
        assertTrue(properties.getEnabledActions().isEmpty());
        assertFalse(properties.isLiveAllowed(ACTION));
    }

    @Test
    @DisplayName("白名单里的 null 元素不影响其它动作码的匹配")
    void nullEntryIsIgnored() {
        S1M3Properties properties = new S1M3Properties();
        List<String> configured = new ArrayList<>();
        configured.add(null);
        configured.add(ACTION);
        properties.setWriteEnabled(true);
        properties.setEnabledActions(configured);

        assertTrue(properties.isLiveAllowed(ACTION));
    }

    @Test
    @DisplayName("默认白名单为空：新动作不会被上一轮登记意外放行")
    void defaultAllowListIsEmpty() {
        S1M3Properties properties = new S1M3Properties();
        properties.setWriteEnabled(true);

        assertTrue(properties.getEnabledActions().isEmpty());
    }

    private static S1M3Properties liveFor(String actionCode) {
        S1M3Properties properties = new S1M3Properties();
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(actionCode));
        return properties;
    }
}
