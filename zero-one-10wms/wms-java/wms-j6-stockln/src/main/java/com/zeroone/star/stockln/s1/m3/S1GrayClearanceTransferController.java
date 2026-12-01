package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/** 灰区清货转移：源库位出货（连占用一起结清）→ 目标库位入库，两笔同事务。 */
@Api(tags = "S1 灰区清货转移（GRAY_CLEARANCE_TRANSFER）")
@RestController
@RequestMapping("/stock/s1")
@ResourcePermission(roles = {"s1_ops", "gly"})
public class S1GrayClearanceTransferController {

    @Resource
    private S1GrayClearanceTransferService grayClearanceTransferService;

    @PostMapping("/gray-clearance-transfer")
    @S1HardAuthorize(
            roles = {"s1_ops", "gly"},
            requireExecGrant = true,
            execGrantAction = S1GrayClearanceTransferService.ACTION_CODE,
            idempotencyServiceName = "j6",
            desc = "灰区清货转移：源库位出货并结清占用、目标库位入库；默认 dry_run，仅记账本不动实物")
    public JsonVO<S1GrayClearanceTransferVO> transfer(@RequestBody S1GrayClearanceTransferRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(grayClearanceTransferService.transfer(request, claims));
    }
}
