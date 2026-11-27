package com.zeroone.star.exportmana.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * <p>
 * 描述：初始化需要的组件
 * </p>
 * <p>
 * S1 回单埋点（{@code ReceiptServiceImpl} / {@code ManyReceiptsServiceImpl}）需要
 * {@code com.zeroone.star.project.s1} 下的作业人解析与流水写入器；
 * 而作业人解析依赖 {@code UserHolder}，后者又依赖 {@code JwtComponent}。
 * wms-common 没有 {@code META-INF/spring.factories}，这些包都必须显式列出，
 * 否则本模块启动时注入会直接失败。
 * </p>
 */
@Configuration
@ComponentScan({"com.zeroone.star.project.components.easyexcel",
        "com.zeroone.star.project.components.pdf",
        "com.zeroone.star.project.components.jwt",
        "com.zeroone.star.project.components.user",
        "com.zeroone.star.project.s1"})
public class ComponentInit {
}
