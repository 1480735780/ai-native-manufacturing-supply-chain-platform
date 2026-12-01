package com.zeroone.star.j5.basezl.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j5.basezl.goods.GoodsDetailDTO;
import com.zeroone.star.project.dto.j5.basezl.goods.GoodsListDTO;
import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 商品明细只读页面（F-003）的前后端契约锁定。
 *
 * 为什么要它：页面表格列与详情抽屉字段是手写的 prop 名，而后端 DTO 字段会随需求变化；
 * j5-basezl 本机未运行时无法用真实返回核对，这里直接把 DTO 经 Jackson 序列化后的
 * 字段名集合锁住——任何一端改名/删字段都会让测试失败，而不是在页面上悄悄变成空白列。
 * 这是纯序列化契约，不启动 Spring 上下文，也不连数据库。
 */
class GoodsContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 页面表格（去掉永远为空的品牌列后）实际绑定的 prop，与 Commodity-detail/index.vue 保持一致 */
    private static final String[] TABLE_PROPS = {
            "shpBianMa", "shpMingCheng", "ywMingCheng", "categoryCode", "shlDanWei",
            "shpGuiGe", "shpTiaoMa", "bzhiQi", "chpShuXing"
    };

    /** 页面详情抽屉渲染的 21 个字段，与 Commodity-detail/index.vue 保持一致 */
    private static final String[] DRAWER_FIELDS = {
            "shpBianMa", "shpMingCheng", "ywMingCheng", "rwMingCheng", "shpPinPai", "categoryCode",
            "chpShuXing", "shpTiaoMa", "shlDanWei", "shpGuiGe", "bzhiQi", "tiJiCm", "zhlKg",
            "jshDanWei", "chlShl", "sysCompanyCode", "sku", "minStock", "acceptanceDays",
            "mpDanCeng", "mpCengGao"
    };

    /** GoodsListDTO 全部 23 个字段（GoodsBaseDTO 7 + GoodsListDTO 自身 16） */
    private static final String[] LIST_FIELDS = {
            "sysCompanyCode", "categoryId", "chpShuXing", "price", "shpBianMa", "shpMingCheng", "shlDanWei",
            "ywMingCheng", "rwMingCheng", "shpBianMakh", "shpGuiGe", "categoryCode", "chlKongZhi",
            "mpDanCeng", "mpCengGao", "jfShpLei", "shpTiaoMa", "bzhiQi", "acceptanceDays",
            "jshDanWei", "tiJiCm", "zhlKg", "chlShl"
    };

    /** 只在 GoodsAddDTO（因而只在详情 DTO）上出现的字段 */
    private static final String[] DETAIL_ONLY_FIELDS = {
            "shpPinPai", "sku", "chDanPin", "kuDanPin", "gaoDanPin", "minStock"
    };

    private static Set<String> jsonFields(Object bean) throws Exception {
        JsonNode node = MAPPER.valueToTree(bean);
        Set<String> names = new TreeSet<>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }

    @Test
    @DisplayName("列表 DTO 经 Jackson 序列化后的字段集合与 GoodsListDTO 声明完全一致（23 个）")
    void listDtoFieldsAreLocked() throws Exception {
        Set<String> fields = jsonFields(new GoodsListDTO());
        assertEquals(new TreeSet<>(Arrays.asList(LIST_FIELDS)), fields,
                "GoodsListDTO 字段集合变化：前端表格列需同步核对");
        assertEquals(23, fields.size());
    }

    @Test
    @DisplayName("列表接口不返回品牌/SKU/最小库存——页面表格不应绑定这些列")
    void listDtoDoesNotExposeDetailOnlyFields() throws Exception {
        Set<String> fields = jsonFields(new GoodsListDTO());
        for (String f : DETAIL_ONLY_FIELDS) {
            assertFalse(fields.contains(f),
                    "GoodsListDTO 出现了 " + f + "：若后端已补齐，可恢复前端表格「品牌」列");
        }
    }

    @Test
    @DisplayName("详情 DTO = 列表 DTO + 6 个 GoodsAddDTO 字段（共 29），覆盖抽屉全部 21 个字段")
    void detailDtoCoversDrawerFields() throws Exception {
        Set<String> detail = jsonFields(new GoodsDetailDTO());
        Set<String> list = jsonFields(new GoodsListDTO());
        assertEquals(29, detail.size());
        assertTrue(detail.containsAll(list), "详情 DTO 必须是列表 DTO 的超集");
        for (String f : DRAWER_FIELDS) {
            assertTrue(detail.contains(f), "详情 DTO 缺少抽屉字段 " + f);
        }
        for (String f : DETAIL_ONLY_FIELDS) {
            assertTrue(detail.contains(f), "详情 DTO 缺少 GoodsAddDTO 字段 " + f);
        }
    }

    @Test
    @DisplayName("页面表格绑定的每个 prop 都在列表 DTO 中（否则该列永远空白）")
    void tablePropsAllExistInListDto() throws Exception {
        Set<String> fields = jsonFields(new GoodsListDTO());
        for (String p : TABLE_PROPS) {
            assertTrue(fields.contains(p), "表格列 " + p + " 不在 GoodsListDTO 中");
        }
    }

    @Test
    @DisplayName("分页外壳含 rows/total，与前端 useBaseDataPage 读取口径一致")
    void pageDtoExposesRowsAndTotal() throws Exception {
        Set<String> fields = jsonFields(new PageDTO<GoodsListDTO>());
        assertTrue(fields.contains("rows"), "前端读取 data.rows");
        assertTrue(fields.contains("total"), "前端读取 data.total");
        assertTrue(fields.containsAll(Arrays.asList("pageIndex", "pageSize", "pages")));
        assertEquals(5, fields.size());
    }

    @Test
    @DisplayName("JsonVO 成功码为 10000、失败码为 9999——前端 requestList 只认 code===10000")
    void jsonVoCodesMatchFrontendGuard() throws Exception {
        JsonNode ok = MAPPER.valueToTree(JsonVO.success("OK"));
        JsonNode fail = MAPPER.valueToTree(JsonVO.fail(null));
        assertEquals(10000, ok.get("code").asInt());
        assertEquals(9999, fail.get("code").asInt());
        assertTrue(ok.has("data") && ok.has("message"));
        assertEquals(3, jsonFields(JsonVO.success("OK")).size(), "JsonVO 只有 code/message/data 三个字段");
    }
}
