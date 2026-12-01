package com.zeroone.star.stockln.controller;

import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import com.zeroone.star.stockln.s1.S1InboundSourceRow;
import com.zeroone.star.stockln.s1.S1LotTrustAggregator;
import com.zeroone.star.stockln.s1.S1LotTrustMapper;
import com.zeroone.star.stockln.vo.S1LotTrustVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;

/**
 * 底座 A · 批次效期可信度查询（只读）。
 *
 * <p>M1b 影子阶段，Agent 轴四只按此接口判定低可信批次，不做任何降渠道锁定；
 * 数据的产生方是收货侧（S2 收货时写 {@code wm_in_qm_i.pro_source}），本接口不写库。</p>
 */
@Api(tags = "效期可信度（底座 A）")
@RestController
@RequestMapping("/stock/expiry-trust")
@ResourcePermission(roles = {"insp_read", "gly"})
public class ExpiryTrustController {

    /** dev 影子阶段的单次聚合上限，避免无索引全表扫描。 */
    private static final int MAX_ROWS = 5000;

    @Resource
    private S1LotTrustMapper s1LotTrustMapper;

    @GetMapping("query-lot-trust")
    @ApiOperation(value = "按批次查询效期可信度（保守最低档）")
    public JsonVO<List<S1LotTrustVO>> queryLotTrust(@RequestParam(required = false) String cusCode,
                                                    @RequestParam(required = false) Integer limit) {
        int effectiveLimit = limit == null || limit <= 0 ? MAX_ROWS : Math.min(limit, MAX_ROWS);
        List<S1InboundSourceRow> rows = s1LotTrustMapper.selectSourceRows(cusCode, effectiveLimit);

        List<S1LotTrustAggregator.SourceRow> sources = new ArrayList<>(rows.size());
        for (S1InboundSourceRow row : rows) {
            sources.add(new S1LotTrustAggregator.SourceRow(
                    row.getCusCode(), row.getGoodsId(), row.getProData(), row.getProSource()));
        }

        List<S1LotTrustVO> result = new ArrayList<>();
        for (S1LotTrustAggregator.LotTrust lot : S1LotTrustAggregator.aggregate(sources)) {
            S1LotTrustVO vo = new S1LotTrustVO();
            vo.setCusCode(lot.getCusCode());
            vo.setGoodsId(lot.getGoodsId());
            vo.setProData(lot.getProData());
            vo.setLotTrustLevel(lot.getLevel());
            vo.setRowCount((long) lot.getRowCount());
            vo.setSources(lot.getSources());
            result.add(vo);
        }
        return JsonVO.success(result);
    }
}
