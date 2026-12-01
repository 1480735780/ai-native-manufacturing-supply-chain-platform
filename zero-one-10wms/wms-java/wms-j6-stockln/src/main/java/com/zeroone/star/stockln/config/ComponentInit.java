package com.zeroone.star.stockln.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * <p>
 * 描述：初始化需要的组件
 * </p>
 * <p>
 * <b>{@code com.zeroone.star.project.s1}</b>：M2 账本（{@code S1LedgerService} /
 * {@code S1LedgerProperties}）已上移到 {@code wms-common}，本模块的上架钩子要注入它。
 * wms-common 没有 {@code META-INF/spring.factories}，里面的 {@code @Component} 不会被
 * 自动注册，必须在这里显式列出来，否则 {@code ToShelvesServiceImpl} 注入失败、服务起不来。
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 * @author 阿伟学长
 * @version 1.0.0
 */
@Configuration
@ComponentScan({"com.zeroone.star.project.components.fastdfs", "com.zeroone.star.project.components.easyexcel","com.zeroone.star.project.components.user","com.zeroone.star.project.components.jwt","com.zeroone.star.project.components.pdf","com.zeroone.star.project.s1"})
public class ComponentInit {

}
