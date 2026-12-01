package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCallRequest;
import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCompensateRequest;
import com.zeroone.star.outgoodsmanage.s1.exec.S1OutsourceCallService;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OutsourceCallVO;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 外包派工端点（M3 首个真实写端点）与它的补偿端点
 * </p>
 *
 * <p>
 * 这两个端点是 <b>M3 安全契约的第一个真实靶子</b>：之前 F-049/F-050/F-051 落的三件套
 * （幂等查询端点、Outbox、跨库补偿对账器）都只是「基础设施」，没有一条真正带
 * {@code X-S1-Exec-Grant} 票据 + 幂等门闩 + 业务写的事务链。没有这条链，
 * 协议测试 1（并发撞键与 409）与测试 2（{@code NOT_FOUND} 在途重试）连被测对象都没有。
 * </p>
 *
 * <p>
 * 路径取 {@code /outbound/s1/outsource-dispatch}，与设计文档 §6.5 里
 * 「`OUTSOURCE_CALL`（`/outbound/s1/outsource-dispatch`，不动 C++ 计费）」逐字对齐。
 * </p>
 *
 * <p>
 * 四道门，缺一不可：
 * </p>
 * <ol>
 *     <li>{@link ResourcePermission}：声明式资源权限（新增端点必须有显式声明）。</li>
 *     <li>{@link S1HardAuthorize} 的角色硬校验，允许仓经理 {@code ckjl} 与管理员 {@code gly}，
 *     并允许巡检 Agent 的服务令牌（{@code allowServiceToken = true}）。</li>
 *     <li>一次性 ExecGrant 票据：验签 + 范围哈希比对 + 事务内消费 jti 防重放。</li>
 *     <li>幂等门闩（{@code idempotencyServiceName = "j7"}）：事务内先插
 *     {@code s1_idempotency_record} 再写业务表，撞键则回放缓存响应。</li>
 * </ol>
 *
 * <p>
 * <b>补偿端点的动作码仍是 {@code OUTSOURCE_CALL}</b>，但它走
 * {@code idempotencyKeyMode = "COMP"}，因此幂等键是 {@code comp:{exec_id}:{step_seq}}。
 * 刻意不发明一个新的动作码：动作码是「这份授权允许干什么」，补偿与正向干的是同一件事
 * （改这张派工单），区别只在方向与幂等键。给补偿单独发明动作码，等于要求签发方
 * 多学一个码，而那正是最容易漏改的地方。
 * </p>
 *
 * <p>
 * 默认 {@code s1.m3.write-enabled=false}：两个端点都能被打穿、被演练，
 * 但不写任何业务表。改成 true 属于 M3 逐动作安全评审的放行动作，不是代码动作。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestController
@RequestMapping("/outbound/s1")
@Api(tags = "S1 外包派工（M3 首个真实写端点）")
public class S1OutsourceCallController {

    @Resource
    private S1OutsourceCallService s1OutsourceCallService;

    /**
     * 派工。
     *
     * @param request 派工请求（同时充当 ExecGrant 范围声明与幂等范围声明）
     * @return 派工结果
     */
    @PostMapping("/outsource-dispatch")
    @ApiOperation("S1 外包派工（M3 首个真实写端点；默认 dry_run，不写业务表）")
    @ResourcePermission(roles = {"ckjl", "gly"})
    @S1HardAuthorize(
            roles = {"ckjl", "gly"},
            allowServiceToken = true,
            requireExecGrant = true,
            execGrantAction = S1OutsourceCallService.ACTION_CODE,
            idempotencyServiceName = "j7",
            desc = "S1 外包派工：一次性 ExecGrant 票据 + 幂等门闩 {exec_id}:{step_seq}，"
                    + "范围必须与请求一致；默认 dry_run"
    )
    public JsonVO<S1OutsourceCallVO> dispatch(@RequestBody S1OutsourceCallRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(s1OutsourceCallService.dispatch(request, claims));
    }

    /**
     * 补偿：撤销一张仍在途的派工。
     *
     * <p>幂等键是 {@link S1IdempotencyKeys#compensationKey(String, int)} 的形态，
     * 与正向记录是两行独立数据——补偿不会覆盖正向记录，事后仍能回答「这一步做没做过」。</p>
     *
     * @param request 补偿请求
     * @return 补偿结果
     */
    @PostMapping("/outsource-dispatch/compensate")
    @ApiOperation("S1 外包派工补偿（撤销 DISPATCHED 派工；幂等键 comp:{exec}:{step}）")
    @ResourcePermission(roles = {"ckjl", "gly"})
    @S1HardAuthorize(
            roles = {"ckjl", "gly"},
            allowServiceToken = true,
            requireExecGrant = true,
            execGrantAction = S1OutsourceCallService.ACTION_CODE,
            idempotencyServiceName = "j7",
            idempotencyKeyMode = S1IdempotencyKeys.MODE_COMPENSATION,
            desc = "S1 外包派工补偿：独立幂等键 comp:{exec_id}:{step_seq}，"
                    + "同事务撤销派工并把正向记录置 COMPENSATED"
    )
    public JsonVO<S1OutsourceCallVO> compensate(@RequestBody S1OutsourceCompensateRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(s1OutsourceCallService.compensate(request, claims));
    }
}
