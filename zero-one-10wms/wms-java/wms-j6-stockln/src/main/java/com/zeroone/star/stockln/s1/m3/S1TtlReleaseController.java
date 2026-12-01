package com.zeroone.star.stockln.s1.m3;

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

/**
 * <p>
 * 描述：TTL_RELEASE 的动作端点（M3 首个 j6 侧写端点）。
 * </p>
 *
 * <p>
 * 四道门叠在同一个方法上：{@code @ResourcePermission} 走菜单级角色，
 * {@code @S1HardAuthorize} 走一次性票据（动作码 {@code TTL_RELEASE}），
 * 切面的幂等门闩负责「同一次执行只释放一次」，账本内核负责
 * 「{@code reserved_high_qty} 不能减成负数」与「冻结仓拒记」。
 * 服务层还会再比一次票据范围——纵深防御，不是重复劳动：
 * 切面拿到的是票据，服务拿到的是请求体，两者不一致时谁说了算必须写死。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 有效期到期释放（TTL_RELEASE）")
@RestController
@RequestMapping("/stock/s1")
@ResourcePermission(roles = {"s1_ops", "gly"})
public class S1TtlReleaseController {

    private final S1TtlReleaseService ttlReleaseService;

    public S1TtlReleaseController(S1TtlReleaseService ttlReleaseService) {
        this.ttlReleaseService = ttlReleaseService;
    }

    @PostMapping("/ttl-release")
    @ApiOperation(value = "有效期到期：把已许给高门槛渠道的预留额度还给可用量")
    @S1HardAuthorize(roles = {"s1_ops", "gly"}, requireExecGrant = true,
            execGrantAction = S1TtlReleaseService.ACTION_CODE, idempotencyServiceName = "j6",
            desc = "S1 TTL_RELEASE：按库位+批次释放高门槛预留；默认 dry_run 不记账")
    public JsonVO<S1TtlReleaseVO> release(@RequestBody S1TtlReleaseRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(ttlReleaseService.release(request, claims));
    }
}
