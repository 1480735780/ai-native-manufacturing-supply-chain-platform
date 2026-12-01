package com.zeroone.star.outgoodsmanage;

//import com.zeroone.star.outgoodsmanage.channel.*;
import com.zeroone.star.outgoodsmanage.channel.MySink;
import com.zeroone.star.outgoodsmanage.channel.MySource;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.cloud.stream.annotation.EnableBinding;

/**
 * <p>
 * 描述：出货管理模块启动类
 * </p>
 *
 * <p>
 * <b>为什么这里显式写 {@code @MapperScan}：</b>M2 账本（{@code S1LedgerMapper}）住在
 * {@code wms-common} 的 {@code com.zeroone.star.project.s1.ledger}，本模块的分波次（ALLOCATE）
 * 与下架（TRANSFER_OUT / RELEASE）要和业务写在同一事务里，必须能注入它。
 * mybatis-plus 的自动扫描只覆盖 {@code @SpringBootApplication} 所在包，扫不到
 * {@code com.zeroone.star.project}。
 * </p>
 * <p>
 * 代价：容器里一旦有 {@code MapperScannerConfigurer}，mybatis-plus 的自动扫描会因
 * {@code @ConditionalOnMissingBean} 整体失效，所以本模块原有的 15 个 {@code @Mapper}
 * 必须靠下面这行显式列出来——新增 Mapper 包时两处都要同步。
 * </p>
 *
 * @author chen
 * @since 2025/2/22 17:23
 */

@SpringBootApplication
@EnableDiscoveryClient
@EnableBinding({MySource.class, MySink.class})
@MapperScan({"com.zeroone.star.outgoodsmanage.mapper",
        "com.zeroone.star.outgoodsmanage.s1.mapper",
        "com.zeroone.star.project.s1.ledger"})
public class OutGoodsManageApplication {
    public static void main(String[] args) {
        SpringApplication.run(OutGoodsManageApplication.class,args);
    }
}
