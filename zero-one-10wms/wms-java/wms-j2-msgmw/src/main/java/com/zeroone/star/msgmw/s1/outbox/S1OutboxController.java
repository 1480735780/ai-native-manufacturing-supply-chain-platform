package com.zeroone.star.msgmw.s1.outbox;

import javax.annotation.Resource;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.vo.JsonVO;

import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;

/**
 * <p>S1 通知 Outbox 的运维入口：查、取消、人工裁决。</p>
 *
 * <p>三个动作都<b>只改 Outbox 自己的状态</b>：不重发不等于发出去了，取消也不等于客户没收到，
 * 所以返回值里保留乐观锁令牌（fencingToken）与证据字段，让调用方看得到"这条通知到底处于哪一步"。</p>
 */
@Api(tags = "S1 通知Outbox")
@RestController
@RequestMapping("/msgmw/s1/outbox")
@ResourcePermission(roles = {"s1_sup", "s1_cs", "ckjl", "gly"})
public class S1OutboxController {

    @Resource
    private S1OutboxService s1OutboxService;

    @ApiOperation("查看一条通知的投递状态")
    @GetMapping("/{outboxId}")
    public JsonVO<S1OutboxVO> detail(@PathVariable("outboxId") String outboxId) {
        return JsonVO.create(S1OutboxVO.from(s1OutboxService.detail(outboxId)), 0, "操作成功");
    }

    @S1HardAuthorize(roles = {"s1_sup", "s1_cs"}, desc = "取消一条尚未发出的 S1 通知：只有 PENDING 可取消，取消不等于客户没收到")
    @ApiOperation("取消一条尚未发出的通知（只有 PENDING 可取消，否则 409）")
    @PostMapping("/{outboxId}/cancel")
    public JsonVO<S1OutboxVO> cancel(@PathVariable("outboxId") String outboxId) {
        return JsonVO.create(S1OutboxVO.from(s1OutboxService.cancel(outboxId)), 0, "操作成功");
    }

    @S1HardAuthorize(roles = {"s1_sup", "s1_cs"}, desc = "人工裁决 MANUAL_CHECK 通知：RETRY_ONCE 会强制递增 fencing_token，ABANDON 终止投递链")
    @ApiOperation("人工裁决 MANUAL_CHECK 的通知：RETRY_ONCE 再发一次 / ABANDON 放弃")
    @PostMapping("/{outboxId}/resolve-manual")
    public JsonVO<S1OutboxVO> resolveManual(@PathVariable("outboxId") String outboxId,
                                            @RequestBody S1ResolveManualRequest request) {
        S1ResolveManualRequest body = request == null ? new S1ResolveManualRequest() : request;
        S1OutboxEntry row = s1OutboxService.resolveManual(outboxId, body.getAction(),
                body.getManualEvidence(), body.getOperatorId());
        return JsonVO.create(S1OutboxVO.from(row), 0, "操作成功");
    }
}
