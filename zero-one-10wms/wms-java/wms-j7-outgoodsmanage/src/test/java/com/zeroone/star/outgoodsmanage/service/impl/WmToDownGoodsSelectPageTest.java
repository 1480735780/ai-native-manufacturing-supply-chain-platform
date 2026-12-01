package com.zeroone.star.outgoodsmanage.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zeroone.star.outgoodsmanage.entity.MvCus;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.MvCusMapper;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickPageDTO;
import com.zeroone.star.project.vo.JsonVO;
import com.zeroone.star.project.vo.j7.adPick.AdPickVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 拣货列表（/adpick/query-all）分页查询的契约测试。
 *
 * <p>背景：S1 M0 把「开始拣货」接到 {@code POST /outbound/s1/ops-start}，前端需要下架明细主键
 * 才能上报作业开始。实测发现该接口有三处既有缺陷，会让页面既拿不到主键、也整页加载失败：</p>
 * <ol>
 *   <li>{@code AdPickVO} 声明了 {@code id} 却从未赋值 → 前端 {@code row.id} 为 undefined，
 *       上报被 {@code if (!row.id) continue} 静默跳过；</li>
 *   <li>筛选条件用 {@code != null} 判断，而页面把空筛选框以空串提交 → 拼出
 *       {@code bin_id_from = ''} 把数据全过滤掉；</li>
 *   <li>结果为空时仍执行 {@code IN ()} 找死主姓名 → MySQL 语法错，把「没查到」变成 500。</li>
 * </ol>
 *
 * <p>本测试锁住上述三条修复，防止回归。</p>
 */
class WmToDownGoodsSelectPageTest {

	private WmToDownGoodsServiceImpl service;
	private WmToDownGoodsMapper wmToDownGoodsMapper;
	private MvCusMapper mvCusMapper;

	@BeforeEach
	void setUp() {
		service = new WmToDownGoodsServiceImpl();
		wmToDownGoodsMapper = mock(WmToDownGoodsMapper.class);
		mvCusMapper = mock(MvCusMapper.class);
		ReflectionTestUtils.setField(service, "wmToDownGoodsMapper", wmToDownGoodsMapper);
		ReflectionTestUtils.setField(service, "mvCusMapper", mvCusMapper);
		ReflectionTestUtils.setField(service, "baseMapper", wmToDownGoodsMapper);
	}

	private static WmToDownGoods row(String id, String cusCode) {
		WmToDownGoods r = new WmToDownGoods();
		r.setId(id);
		r.setCusCode(cusCode);
		r.setOrderId("SO-" + id);
		r.setGoodsName("商品-" + id);
		r.setImCusCode("IM-" + id);
		r.setBaseGoodscount("5");
		return r;
	}

	private static MvCus cus(String code, String name) {
		MvCus c = new MvCus();
		c.setCusCode(code);
		c.setCusName(name);
		return c;
	}

	@SuppressWarnings("unchecked")
	private Page<WmToDownGoods> stubRecords(List<WmToDownGoods> rows) {
		Page<WmToDownGoods> ret = new Page<>(1, 10);
		ret.setRecords(rows);
		ret.setTotal(rows.size());
		when(wmToDownGoodsMapper.selectPage(any(IPage.class), any(Wrapper.class))).thenReturn(ret);
		return ret;
	}

	@Test
	@DisplayName("分页结果里的下架明细主键必须回填到 AdPickVO.id")
	void selectPageFillsAdPickVoId() {
		stubRecords(Collections.singletonList(row("PROBE-UI-PICK-1", "C001")));
		when(mvCusMapper.selectList(any(Wrapper.class))).thenReturn(Collections.singletonList(cus("C001", "客户甲")));

		AdPickPageDTO query = new AdPickPageDTO();
		query.setPageIndex(1L);
		query.setPageSize(10L);

		JsonVO<PageDTO<AdPickVO>> resp = service.selectPage(query);

		assertNotNull(resp);
		PageDTO<AdPickVO> data = resp.getData();
		assertEquals(1, data.getRows().size());
		AdPickVO vo = data.getRows().get(0);
		// 关键断言：没有 id，前端「开始拣货」就永远无法上报作业开始
		assertEquals("PROBE-UI-PICK-1", vo.getId());
		assertEquals("客户甲", vo.getCusName());
	}

	@Test
	@DisplayName("空串筛选参数视为未筛选，不得拼进 SQL 条件")
	void selectPageIgnoresBlankFilterParams() {
		stubRecords(Collections.singletonList(row("X-1", "C001")));
		when(mvCusMapper.selectList(any(Wrapper.class))).thenReturn(new ArrayList<>());

		AdPickPageDTO query = new AdPickPageDTO();
		query.setPageIndex(1L);
		query.setPageSize(10L);
		// 前端页面把这些筛选框以空串提交
		query.setOrderId("");
		query.setGoodsId("");
		query.setGoodsName("");
		query.setImCusCode("");
		query.setCusCode("");
		query.setBinIdFrom("");
		query.setBinIdTo("");
		query.setOmBeiZhu("");

		service.selectPage(query);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Wrapper<WmToDownGoods>> captor = ArgumentCaptor.forClass(Wrapper.class);
		verify(wmToDownGoodsMapper).selectPage(any(IPage.class), captor.capture());
		String sqlSegment = captor.getValue().getSqlSegment();
		assertFalse(sqlSegment.contains("bin_id_from"), "空串不应生成 bin_id_from 条件，实际：" + sqlSegment);
		assertFalse(sqlSegment.contains("order_id"), "空串不应生成 order_id 条件，实际：" + sqlSegment);
		assertFalse(sqlSegment.contains("goods_name"), "空串不应生成 goods_name 条件，实际：" + sqlSegment);
	}

	@Test
	@DisplayName("结果为空时不得执行 IN ()，也不应抛 SQL 语法错")
	void selectPageSkipsCusQueryWhenNoRows() {
		stubRecords(Collections.emptyList());

		AdPickPageDTO query = new AdPickPageDTO();
		query.setPageIndex(1L);
		query.setPageSize(10L);
		query.setBinIdFrom("NOT-MATCH");

		JsonVO<PageDTO<AdPickVO>> resp = service.selectPage(query);

		assertTrue(resp.getData().getRows().isEmpty());
		// 关键断言：cusCodes 为空时若仍调 selectList，MyBatis-Plus 会拼出 IN ()，MySQL 直接报语法错
		verify(mvCusMapper, never()).selectList(any(Wrapper.class));
	}

	@Test
	@DisplayName("分页参数为空时回落 1/10，不得拆箱 NPE")
	void selectPageDefaultsPaginationWhenNull() {
		stubRecords(Collections.singletonList(row("X-2", "C001")));
		when(mvCusMapper.selectList(any(Wrapper.class))).thenReturn(new ArrayList<>());

		AdPickPageDTO query = new AdPickPageDTO();
		// pageIndex / pageSize 是 Long 且可空，页面不带参数时原实现会 NPE
		query.setPageIndex(null);
		query.setPageSize(null);

		service.selectPage(query);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<IPage<WmToDownGoods>> captor = ArgumentCaptor.forClass(IPage.class);
		verify(wmToDownGoodsMapper).selectPage(captor.capture(), any(Wrapper.class));
		assertEquals(1L, captor.getValue().getCurrent());
		assertEquals(10L, captor.getValue().getSize());
	}

	@Test
	@DisplayName("有条件时仍按条件过滤（修复不能把筛选能力一起关掉）")
	void selectPageKeepsNonBlankFilters() {
		stubRecords(Collections.emptyList());

		AdPickPageDTO query = new AdPickPageDTO();
		query.setPageIndex(1L);
		query.setPageSize(10L);
		query.setGoodsName("PROBE-UI-下架");

		service.selectPage(query);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Wrapper<WmToDownGoods>> captor = ArgumentCaptor.forClass(Wrapper.class);
		verify(wmToDownGoodsMapper).selectPage(any(IPage.class), captor.capture());
		assertTrue(captor.getValue().getSqlSegment().contains("goods_name"));
	}
}
