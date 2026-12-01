package com.zeroone.star.msgmw.s1.notice;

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
 * 描述：OWNER_CLEARANCE_NOTICE 的动作端点（货主放行结果通知）。
 * </p>
 *
 * <p>
 * 与客户通知共用一张 Outbox 表、一套状态机与一个 advice，但动作码不同：
 * 票据里写的是 `OWNER_CLEARANCE_NOTICE`，服务层会比对，混用直接 403。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 货主放行通知（OWNER_CLEARANCE_NOTICE）")
@RestController
@RequestMapping("/msgmw/s1")
@ResourcePermission(roles = {"s1_cs", "s1_sup"})
public class S1OwnerClearanceNoticeController {

    private final S1OwnerClearanceNoticeService ownerClearanceNoticeService;

    public S1OwnerClearanceNoticeController(S1OwnerClearanceNoticeService ownerClearanceNoticeService) {
        this.ownerClearanceNoticeService = ownerClearanceNoticeService;
    }

    @PostMapping("/owner-clearance-notice")
    @ApiOperation(value = "货主放行结果通知：入队待发，默认 dry_run")
    @S1HardAuthorize(roles = {"s1_cs", "s1_sup"}, requireExecGrant = true,
            execGrantAction = S1OwnerClearanceNoticeService.ACTION_CODE, idempotencyServiceName = "j2",
            desc = "S1 OWNER_CLEARANCE_NOTICE：按货主×波次×模板×日去重入队；默认 dry_run 不入队")
    public JsonVO<S1CustomerNoticeVO> notify(@RequestBody S1CustomerNoticeRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(ownerClearanceNoticeService.notify(request, claims));
    }
}
