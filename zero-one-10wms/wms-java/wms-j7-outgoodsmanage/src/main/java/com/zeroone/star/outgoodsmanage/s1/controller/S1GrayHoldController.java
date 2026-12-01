package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.dto.S1GrayHoldRequest;
import com.zeroone.star.outgoodsmanage.s1.service.S1GrayHoldService;
import com.zeroone.star.outgoodsmanage.s1.vo.S1GrayHoldVO;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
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
 * 描述：S1 灰区挂起受理端点（M1a：只受理，不执行外部写）
 * </p>
 *
 * <p>
 * 路径取 {@code POST /outbound/s1/lot/gray-hold}，与网关 {@code fallback-exec-token-paths}
 * 里已经预留的同一条路径对齐：网关放行到这条路径时下游不能是 404，
 * 否则「兜底执行令牌」这条退路在 M3 真正启用前就是断的。
 * </p>
 *
 * <p>
 * 鉴权是三道，缺一不可：
 * </p>
 * <ol>
 *     <li>{@link ResourcePermission}：声明式资源权限（ADR-022 门禁要求新增端点必须有显式声明），
 *     它不改库、不刷新网关缓存，只做声明。</li>
 *     <li>{@link S1HardAuthorize}：运行时角色硬校验，允许仓经理 {@code ckjl} 与管理员 {@code gly}，
 *     同时允许服务令牌（巡检 Agent 用 {@code agent_*} 令牌调用）。</li>
 *     <li>一次性授权票据：{@code requireExecGrant = true} 时切面会验签
 *     {@code X-S1-Exec-Grant}、比对请求体算出的目标范围哈希，并在业务事务内消费 jti 防重放。</li>
 * </ol>
 *
 * <p>
 * 第 3 道是关键：只做角色校验的话，任何拿到仓经理账号的人都能对任意单据发起挂起；
 * 有了票据，授权必须来自一次显式签发、且只对本次声明的仓库/货主/实体生效。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestController
@RequestMapping("/outbound/s1")
@Api(tags = "S1 灰区挂起受理面")
public class S1GrayHoldController {

    @Resource
    private S1GrayHoldService s1GrayHoldService;

    /**
     * 受理一次灰区挂起。
     *
     * @param request 挂起请求（同时充当 ExecGrant 的目标范围声明）
     * @return 受理结果
     */
    @PostMapping("/lot/gray-hold")
    @ApiOperation("S1 灰区挂起受理（M1a 阶段只受理不执行外部写）")
    @ResourcePermission(roles = {"ckjl", "gly"})
    @S1HardAuthorize(
            roles = {"ckjl", "gly"},
            allowServiceToken = true,
            requireExecGrant = true,
            execGrantAction = S1GrayHoldService.ACTION_CODE,
            desc = "S1 灰区挂起：需要一次性 ExecGrant 票据，范围必须与请求一致"
    )
    public JsonVO<S1GrayHoldVO> grayHold(@RequestBody S1GrayHoldRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(s1GrayHoldService.accept(request, claims));
    }
}
