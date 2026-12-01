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
 * 描述：CUSTOMER_NOTICE 的动作端点——把「通知客户」排进 Outbox。
 * </p>
 *
 * <p>
 * 注意这里只入队、不发信：发信由 {@code S1OutboxWorker} 带租约与栅栏号去做。
 * 端点返回 {@code PENDING} 是正确语义，不是「已送达」。
 * </p>
 *
 * <p>
 * 授权链与 j7 的写端点同形：{@code @ResourcePermission} 管菜单角色，
 * {@code @S1HardAuthorize} 管一次性票据，幂等门闩管「同一步骤只入队一次」。
 * j2 的启动类必须扫到 {@code com.zeroone.star.project.s1.authorize}，否则注解是空壳
 * （F-058 已补并加了守护测试）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 客户通知（CUSTOMER_NOTICE）")
@RestController
@RequestMapping("/msgmw/s1")
@ResourcePermission(roles = {"s1_cs", "s1_sup"})
public class S1CustomerNoticeController {

    private final S1CustomerNoticeService customerNoticeService;

    public S1CustomerNoticeController(S1CustomerNoticeService customerNoticeService) {
        this.customerNoticeService = customerNoticeService;
    }

    @PostMapping("/customer-notice")
    @ApiOperation(value = "客户通知入队：24 小时内同客户同波次同模板只入队一次")
    @S1HardAuthorize(roles = {"s1_cs", "s1_sup"}, requireExecGrant = true,
            execGrantAction = S1CustomerNoticeService.ACTION_CODE, idempotencyServiceName = "j2",
            desc = "S1 CUSTOMER_NOTICE：写入 s1_notice_outbox，默认 dry_run 不入队")
    public JsonVO<S1CustomerNoticeVO> notify(@RequestBody S1CustomerNoticeRequest request) {
        S1ExecGrantClaims claims = S1HardAuthorizeAspect.currentExecGrantClaims();
        return JsonVO.success(customerNoticeService.notify(request, claims));
    }
}
