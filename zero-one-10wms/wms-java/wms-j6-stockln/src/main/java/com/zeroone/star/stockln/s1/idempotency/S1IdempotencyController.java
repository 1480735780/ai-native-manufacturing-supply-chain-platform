package com.zeroone.star.stockln.s1.idempotency;

import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 统一幂等查询端点（j6 侧）
 * </p>
 *
 * <p>
 * 契约见设计文档 §6.3 附录 C：写端点超时后，调用方拿<b>原幂等键</b>来这里对账，
 * 而不是靠"没收到响应"推测结果。三个服务各暴露一份（j6/j7/msgmw），读的是同一张表。
 * </p>
 *
 * <p>
 * <b>为什么同时给了路径参数和查询参数两个入口：</b>补偿键是 {@code comp:{exec_id}:{step_seq}}，
 * 带花括号；花括号在 URL 路径里是合法的但必须百分号编码（{@code %7B}），
 * 有些网关/客户端会把它解码后再转发，导致路径参数匹配失败。查询参数没有这个问题，
 * 所以留一个 {@code ?idempotencyKey=} 的等价入口，两条路走同一个服务、语义完全一致。
 * </p>
 *
 * <p>
 * 只读端点：不改任何状态，因此只做 {@code @ResourcePermission} 角色校验，
 * 不挂 {@code @S1HardAuthorize}（那是一次性执行授权，用的是另一套 jti 账）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 幂等对账")
@RestController
@RequestMapping("/stock/s1/idempotency")
@ResourcePermission(roles = {"s1_sup"})
public class S1IdempotencyController {

    @Resource
    private S1IdempotencyLookupService lookupService;

    @GetMapping("/{idempotencyKey:.+}")
    @ApiOperation(value = "按幂等键对账：返回 SUCCEEDED / COMPENSATED / COMMITTED_PENDING_RESP / NOT_FOUND / FAILED_TERMINAL 之一")
    public JsonVO<S1IdempotencyView> byPath(@PathVariable("idempotencyKey") String idempotencyKey) {
        return JsonVO.success(lookupService.lookup(idempotencyKey));
    }

    @GetMapping
    @ApiOperation(value = "按幂等键对账（查询参数形式，便于传带花括号的补偿键）")
    public JsonVO<S1IdempotencyView> byQuery(
            @RequestParam(value = "idempotencyKey", required = false) String idempotencyKey) {
        return JsonVO.success(lookupService.lookup(idempotencyKey));
    }
}
