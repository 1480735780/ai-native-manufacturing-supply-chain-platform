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
 * 描述：TTL_RESTORE 的动作端点——把促销锁住的可用量还回去。
 * </p>
 *
 * <p>
 * 与 {@code /stock/s1/ttl-promo-lock} 成对：加锁与还锁必须是两个动作码、两个端点。
 * 一个方法里用 {@code direction} 参数切换，最终一定会有人在调用时传错方向。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 归还促销锁（TTL_RESTORE）")
@RestController
@RequestMapping("/stock/s1")
@ResourcePermission(roles = {"s1_ops", "gly"})
public class S1TtlRestoreController {

    private final S1TtlRestoreService ttlRestoreService;

    public S1TtlRestoreController(S1TtlRestoreService ttlRestoreService) {
        this.ttlRestoreService = ttlRestoreService;
    }

    @PostMapping("/ttl-restore")
    @ApiOperation(value = "归还促销锁：把临时锁住的可用量释放回可用量")
    @S1HardAuthorize(roles = {"s1_ops", "gly"}, requireExecGrant = true,
            execGrantAction = S1TtlRestoreService.ACTION_CODE, idempotencyServiceName = "j6",
            desc = "S1 TTL_RESTORE：归还促销锁；默认 dry_run 不记账")
    public JsonVO<S1TtlRestoreVO> restore(@RequestBody S1TtlRestoreRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(ttlRestoreService.restore(request, claims));
    }
}
