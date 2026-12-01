package com.zeroone.star.outgoodsmanage.s1.mapper;

import com.zeroone.star.outgoodsmanage.s1.whitelist.S1OmStaWhitelistRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * <p>
 * 描述：出库单终态白名单查询（{@code md_om_sta_whitelist}）。
 * </p>
 *
 * <p>
 * <b>为什么时间窗在 SQL 里过滤</b>：{@code effective_from/effective_to} 的语义是
 * 「此刻是否命中」，只能由数据库的 {@code NOW(3)} 回答。Java 侧再算一遍会引入
 * 「应用机时钟 vs 数据库时钟」的第二口径 —— 这类偏差在夜班时段最容易出现，
 * 而扣减在途实物恰好发生在夜班。所以行对象不带时间窗。
 * </p>
 *
 * <p>
 * <b>为什么同时取全局行与仓库专属行</b>：优先级（专属 &gt; 全局、DENY &gt; ALLOW）
 * 需要两侧都看到才能判定；交给 SQL 只取一侧，优先级规则就被拆到两层实现里了。
 * 本表行数是个位数（方案 A 的种子只有 7 行），一次全取没有成本。
 * </p>
 *
 * <p>
 * 表不存在或列缺失时本查询会抛 {@code BadSqlGrammarException}，
 * 由 {@code S1OmStaWhitelistResolver} 捕获并回退常量桶 —— 这是 R6 落地前的
 * 兼容路径，不是静默容错：回退一定打 WARN 日志。
 * </p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
@Mapper
public interface S1OmStaWhitelistMapper {

    /**
     * 取「对给定仓库生效」的全部白名单行：全局行（{@code warehouse_code=''}）加该仓库的专属行。
     *
     * @param warehouseCode 仓库编码；null / 空白按全局查（只取 {@code warehouse_code=''}）
     * @return 生效中的行；无表数据返回空列表，不当 null
     */
    @Select("SELECT warehouse_code AS warehouseCode,"
            + " om_sta AS omSta,"
            + " effect AS effect,"
            + " require_qty_src AS requireQtySrc"
            + " FROM md_om_sta_whitelist"
            + " WHERE warehouse_code IN ('', #{warehouseCode})"
            + "   AND (effective_from IS NULL OR effective_from <= NOW(3))"
            + "   AND (effective_to IS NULL OR effective_to > NOW(3))")
    List<S1OmStaWhitelistRow> selectEffective(@Param("warehouseCode") String warehouseCode);
}
