package com.zeroone.star.stockln;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * <p>
 * 描述：服务器启动入口
 * </p>
 * <p>
 * <b>为什么这里显式写 {@code @MapperScan}：</b>M2 账本（{@code S1LedgerMapper}）已从本模块上移到
 * {@code wms-common} 的 {@code com.zeroone.star.project.s1.ledger}，以便 j7 分波次、j8 回单共用同一套
 * 记账内核。mybatis-plus 的自动扫描只覆盖 {@code @SpringBootApplication} 所在包
 * （{@code com.zeroone.star.stockln}），扫不到 {@code com.zeroone.star.project}，账本 Mapper 会注册不上。
 * </p>
 * <p>
 * 但一旦容器里出现 {@code MapperScannerConfigurer}，mybatis-plus 的
 * {@code AutoConfiguredMapperScannerRegistrar} 就会因为
 * {@code @ConditionalOnMissingBean} 整体失效——本模块原本靠 {@code @Mapper} 注解自动注册的
 * 15 个 Mapper 会全部丢失。因此必须把原包也一并列出来，且以后新增 Mapper 包时两处都要同步。
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 * @author 阿伟学长
 * @version 1.0.0
 */
@SpringBootApplication
@EnableDiscoveryClient
@MapperScan({"com.zeroone.star.stockln.mapper",
        "com.zeroone.star.stockln.s1",
        "com.zeroone.star.stockln.s1.ledger",
        "com.zeroone.star.stockln.s1.backfill",
        "com.zeroone.star.stockln.s1.reconcile",
        "com.zeroone.star.project.s1.ledger"})
public class StocklnApplication {

    public static void main(String[] args) {
        SpringApplication.run(StocklnApplication.class, args);
    }

}
