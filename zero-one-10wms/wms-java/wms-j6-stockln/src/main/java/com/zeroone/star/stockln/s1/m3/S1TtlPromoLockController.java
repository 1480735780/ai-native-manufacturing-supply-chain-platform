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
 * TTL_PROMO_LOCK 的动作端点：把可用量临时锁给促销。
 *
 * <p>四道门与 TTL_RELEASE 同形：`@ResourcePermission` 管角色，`@S1HardAuthorize` 管票据与幂等，
 * 服务层再比一次票据范围，账本内核管「不能减成负数」与「冻结仓拒记」。</p>
 */
@Api(tags = "S1 促销锁（TTL_PROMO_LOCK）")
@RestController
@RequestMapping("/stock/s1")
@ResourcePermission(roles = {"s1_ops", "gly"})
public class S1TtlPromoLockController {

    private final S1TtlPromoLockService promoLockService;

    public S1TtlPromoLockController(S1TtlPromoLockService promoLockService) {
        this.promoLockService = promoLockService;
    }

    @PostMapping("/ttl-promo-lock")
    @ApiOperation(value = "促销锁：把可用量临时锁住，锁的是 locked_temp_qty")
    @S1HardAuthorize(roles = {"s1_ops", "gly"}, requireExecGrant = true,
            execGrantAction = S1TtlPromoLockService.ACTION_CODE, idempotencyServiceName = "j6",
            desc = "S1 TTL_PROMO_LOCK：按库位+批次加促销锁；默认 dry_run 不记账")
    public JsonVO<S1TtlPromoLockVO> lock(@RequestBody S1TtlPromoLockRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(promoLockService.lock(request, claims));
    }
}
