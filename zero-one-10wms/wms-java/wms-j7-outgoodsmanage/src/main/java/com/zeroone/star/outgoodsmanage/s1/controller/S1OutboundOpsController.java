package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.dto.S1OpsStartRequest;
import com.zeroone.star.outgoodsmanage.s1.security.S1ServiceTokenGuard;
import com.zeroone.star.outgoodsmanage.s1.security.S1ServiceTokenScope;
import com.zeroone.star.outgoodsmanage.s1.service.S1OutboundOpsService;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsSnapshotVO;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsStartVO;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 出库作业流水面（M0）
 * </p>
 *
 * <p>
 * 两个端点的鉴权策略刻意不同，不统一加注解是有意为之：
 * </p>
 * <ul>
 *     <li><b>{@code POST /outbound/s1/ops-start}</b> 是<b>写</b>端点，会往流水表落数据，
 *     必须走 {@link S1HardAuthorize} 运行时硬鉴权。角色白名单取
 *     {@code cg / ckjl / gly}（今天已存在的仓管、仓经理、管理员）加上
 *     {@code s1_ldr / s1_sup}（M1a 才会 seed 的班组长与调度主管）。
 *     前向兼容写在代码里，避免 M1a 时再回头改鉴权逻辑。</li>
 *     <li><b>{@code GET /outbound/s1/ops-snapshot}</b> 是<b>只读</b>端点，调用方是 Python 巡检服务，
 *     走的是网关三槽服务令牌（{@code insp_read} / {@code agent_service}）。
 *     网关 {@code service-token-paths} 精确白名单是第一道；应用层由
 *     {@link S1ServiceTokenGuard} 做第二道强校验（服务令牌类型 + {@code warehouse_scope}
 *     仓库范围，或人类账号的 {@code insp_read} 角色）。</li>
 * </ul>
 *
 * <p>
 * 两个端点都额外声明了 {@link ResourcePermission}（ADR-022 门禁要求「新增端点必须有显式权限声明」，
 * 见 {@code .dsh-scratch/check-resource-permissions.mjs}）。它<b>只是声明</b>，不修改数据库、
 * 不刷新网关缓存、也不在运行时放行或拦截；真正的运行时门禁分别由上文的
 * {@link S1HardAuthorize}（写端点）与网关服务令牌白名单（只读端点）承担。
 * 声明的角色与 {@code seed_s1_day0_ops_endpoints.sql} 里的资源绑定保持一致，
 * 用于「审计关闭后由网关按角色校验」的目标态。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestController
@RequestMapping("/outbound/s1")
@Api(tags = "S1 出库作业流水面")
public class S1OutboundOpsController {

    @Resource
    private S1OutboundOpsService s1OutboundOpsService;

    @Resource
    private S1ServiceTokenGuard s1ServiceTokenGuard;

    /**
     * 上报一次「作业开始」。
     * <p>
     * 班组长代报时把被代报人账号放进 {@code operatorId}，服务端据此落 {@code proxy_by}；
     * 本人自己上报时不填，{@code proxy_by} 保持 null。
     * </p>
     *
     * @param request 上报请求
     * @return 上报结果，含是否真正落库与是否发生降级
     */
    @PostMapping("/ops-start")
    @ApiOperation("S1 上报作业开始（Day 0 流水埋点）")
    @ResourcePermission(roles = {"cg", "ckjl", "gly"})
    @S1HardAuthorize(
            roles = {"cg", "ckjl", "gly", "s1_ldr", "s1_sup"},
            desc = "S1 作业开始上报：允许现场作业角色与其上级，服务令牌一律拒绝"
    )
    public JsonVO<S1OpsStartVO> opsStart(@RequestBody S1OpsStartRequest request) {
        return JsonVO.success(s1OutboundOpsService.startOps(request));
    }

    /**
     * 读取作业水位快照。
     * <p>
     * 返回值中的 {@code observedAt} 是所有队列共用的同一时刻；
     * 下游若发现该时刻明显滞后于自己的时钟，应视为数据陈旧而不是「队列为空」。
     * </p>
     *
     * <p>
     * 应用层强校验由 {@link S1ServiceTokenGuard} 承担：验签后要求调用方是服务令牌
     * （{@code token_use=agent_service}，且 {@code warehouse_scope} 覆盖本次请求的仓）
     * 或持有 {@code insp_read} 角色的人类账号，否则 401/403。
     * 网关的 {@code service-token-paths} 精确白名单只是第一道，不能替代这里——
     * 否则任何一枚服务令牌都能读任意仓的水位，仓库范围声明形同摆设。
     * </p>
     *
     * @param warehouseCode 目标仓库，可省略（省略时取部署仓 {@code s1.event.warehouse}）
     * @return 快照
     */
    @GetMapping("/ops-snapshot")
    @ApiOperation("S1 作业水位快照（只读，供巡检服务拉取）")
    @ResourcePermission(roles = {"insp_read"})
    public JsonVO<S1OpsSnapshotVO> opsSnapshot(
            @RequestParam(value = "warehouseCode", required = false) String warehouseCode) {
        S1ServiceTokenScope scope = s1ServiceTokenGuard.verify(warehouseCode);
        return JsonVO.success(s1OutboundOpsService.snapshot(scope.getResolvedWarehouse()));
    }
}
