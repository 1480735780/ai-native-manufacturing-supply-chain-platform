package com.zeroone.star.message.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * <p>
 * 描述：初始化需要的组件
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 * @author 阿伟学长
 * @version 1.0.0
 */
@Configuration
@ComponentScan({
        "com.zeroone.star.project.components.fastdfs",
        "com.zeroone.star.project.components.easyexcel",
        "com.zeroone.star.project.components.mail",
        "com.zeroone.star.project.components.sms.aliyun",
        // S1 硬鉴权切面：不扫这个包，@S1HardAuthorize 在编译期与运行期都不报错，
        // 但它只是注释——端点等于裸奔（同 F-058 在 j2-msgmw 踩过的坑）。
        "com.zeroone.star.project.s1.authorize",
})
public class ComponentInit {
}
