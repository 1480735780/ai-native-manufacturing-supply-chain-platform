package com.zeroone.star.outgoodsmanage.controller;


import com.zeroone.star.outgoodsmanage.service.IWmOmNoticeHService;
import com.zeroone.star.outgoodsmanage.service.IWmToDownGoodsService;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j7.zccheck.*;
import com.zeroone.star.outgoodsmanage.service.ILoadCheckService;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j7.zccheck.BatchCheckDTO;
import com.zeroone.star.project.j7.zccheck.CheckApis;
import com.zeroone.star.project.j7.zccheck.LoadCheckApis;
import com.zeroone.star.project.j7.zccheck.LoadingReviewApis;
import com.zeroone.star.project.query.j7.zccheck.ZcCheckQuery;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;
import java.util.stream.Collectors;

/**
 * <p>
 * 描述：装车复核接口实现
 * </p>
 *
 * <p>
 * 复核是两个写端点，{@code batch-check} 与 {@code modify-review-by-list} 直接落库改复核状态。
 * 《S1 代码实施设计文档 v2.3-rc1》§6.5 第 3 条要求给这两个端点补齐后端鉴权，
 * 目的是「彻底防止绕过前端直调复核写接口」：S1 抽屉与巡检 Agent 都可能触发复核动作，
 * 没有后端硬校验的话，任何拿到 token 的人都能直调改状态。
 * </p>
 *
 * <p>
 * 这里同时声明两层：
 * </p>
 * <ul>
 *     <li>{@code @ResourcePermission}：声明式，交给静态门禁（ADR-022）与后续网关资源角色矩阵使用，
 *     本身不拦截请求；</li>
 *     <li>{@code @S1HardAuthorize}：运行时真正生效的硬校验，由 {@code S1HardAuthorizeAspect}
 *     按当前登录用户的实际角色判定，不通过直接 401/403。</li>
 * </ul>
 *
 * <p>
 * {@code allowServiceToken} 保持默认 false：复核是人的动作，S1 服务令牌（agent_*）必须被物理拒绝，
 * 否则 Agent 可以以机器身份替人完成复核。
 * </p>
 *
 * <p>
 * 只读端点 {@code query-all} 不在本次加固范围内：设计文档 §6.5 第 3 条只点名了两个写端点，
 * 不动它可以避免顺手改变既有接口契约。
 * </p>
 *
 * @author chen
 * @since 2025/2/25 17:15
 */
@RestController
@RequestMapping("/zc-check/")
@Api(tags = "装车复核接口实现")
public class LoadCheckController implements LoadCheckApis, LoadingReviewApis, CheckApis {

    @Resource
    ILoadCheckService iService;

    @Autowired
    IWmToDownGoodsService wmToDownGoodsService;

    @GetMapping("query-all")
    @ApiOperation("获取复核列表（条件+分页）")
    @Override
    public JsonVO<PageDTO<CheckListDTO>> queryAll(ZcCheckQuery zcCheckQuery) {
        return JsonVO.success(wmToDownGoodsService.queryAll(zcCheckQuery));
    }

    @PostMapping("batch-check")
    @ApiOperation("批量复核")
    @ResourcePermission(roles = {"s1_ldr", "cg", "gly"})
    @S1HardAuthorize(roles = {"s1_ldr", "cg", "gly"})
    @Override
    public JsonVO<List<CheckDTO>> checkModify(@RequestBody List<CheckDTO> batchCheckDTO) {
        List<CheckDTO> batchCheckDTOList = iService.updateBatchCheck(batchCheckDTO);
        if (batchCheckDTOList != null)
            return JsonVO.success(batchCheckDTOList);
        else return JsonVO.fail(batchCheckDTOList);
    }

    @Override
    @ApiOperation("一键复核")
    @PostMapping("modify-review-by-list")
    @ResourcePermission(roles = {"s1_ldr", "cg", "gly"})
    @S1HardAuthorize(roles = {"s1_ldr", "cg", "gly"})
    public JsonVO<String> oneClickReview(@RequestBody OneClickReviewDTO oneClickReviewDTO) {
        List<String> reviewIds = oneClickReviewDTO.getOmNoticeIds();
        if (reviewIds == null || reviewIds.isEmpty()) {
            return JsonVO.create(null, 400, "请选择要复核的通知单");
        }
        // 事务、加锁顺序与流水埋点全部在服务层完成，控制器只负责参数校验与响应包装
        iService.oneClickReview(reviewIds);
        return JsonVO.success("一键复核成功！");
    }


}
