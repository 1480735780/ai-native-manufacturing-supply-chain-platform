package com.zeroone.star.outgoodsmanage.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * <p>
 * 描述：初始化需要的组件
 * </p>
 * <p>
 * {@code com.zeroone.star.project.s1} 是 wms-common 内新增的 S1 基础件包
 * （硬鉴权切面、作业人解析、状态流水写入器）；{@code com.zeroone.star.project.s2}
 * 是 S2 场景 A0 的月台锁件（{@code DockKeyResolver} / {@code DockLockAnchorGuard} /
 * {@code DockOverlapGuard}）。wms-common 没有 {@code META-INF/spring.factories}，
 * 其中的 {@code @Component} 不会自动注册，因此必须在这里显式列出，
 * 否则 S1 埋点或 {@code WmPlatIoServiceImpl} 的构造注入会在启动时直接
 * {@code NoSuchBeanDefinitionException}。
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 * @author 阿伟学长
 * @version 1.0.0
 */
@Configuration
@ComponentScan({"com.zeroone.star.project.components.fastdfs", "com.zeroone.star.project.components.easyexcel",
        "com.zeroone.star.project.components.easyexcel",
        "com.zeroone.star.project.components.user",
        "com.zeroone.star.project.components.jwt",
        "com.zeroone.star.project.components.pdf",
        "com.zeroone.star.project.s1",
        "com.zeroone.star.project.s2"})
public class ComponentInit {
}
