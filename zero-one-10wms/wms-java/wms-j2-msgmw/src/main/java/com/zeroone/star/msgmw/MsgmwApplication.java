package com.zeroone.star.msgmw;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * <p>
 * 描述：程序启动入口
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 *
 * @author 阿伟学长
 * @version 1.0.0
 */
@SpringBootApplication
@EnableDiscoveryClient
@EnableScheduling
/**
 * <p>扫描范围必须显式包含 {@code com.zeroone.star.project.s1.authorize}。</p>
 *
 * <p>{@code @S1HardAuthorize} 本身只是一个注解：真正拦人的是
 * {@link com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect}。切面不在容器里时，
 * 端点上的注解不会报错、也不会生效，看上去有保护，实际是全开的。j7 早就扫了
 * （其 ComponentInit 扫 {@code com.zeroone.star.project.s1}），j2 之前漏了这一段，
 * 所以 Outbox 的 {@code /cancel} 与 {@code /resolve-manual} 只有类级
 * {@code @ResourcePermission} 兜底 —— 那是"页面上看不到按钮"级别的约束，不是接口级硬门槛。</p>
 */
@ComponentScan(basePackages = {"com.zeroone.star.project.components.user","com.zeroone.star.project.components.jwt","com.zeroone.star.project.s1.authorize","com.zeroone.star.msgmw"})
public class MsgmwApplication {
    public static void main(String[] args) {
        SpringApplication.run(MsgmwApplication.class, args);
    }

}
