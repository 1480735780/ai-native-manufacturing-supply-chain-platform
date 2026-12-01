package com.zeroone.star.stockln.s1.backfill;

import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 期初回填作业的运维入口（停窗期把业务真账搬进账本）
 * </p>
 *
 * <p>
 * 两个端点，一个只算、一个真写：
 * </p>
 * <ul>
 *     <li>{@code plan} —— 试算，只出行数核对、差异清单和跳过原因，不碰账本；</li>
 *     <li>{@code apply} —— 真正入账，必须显式带 {@code confirm=true}，避免手滑在非停窗窗口写余额。</li>
 * </ul>
 *
 * <p>
 * 写权限只有 {@code s1_sup}（见 M2 冻结清单 9.1：只有 s1_sup / 服务令牌可写账本）。
 * 这里用 {@code @ResourcePermission} 声明资源归属，用 {@code @S1HardAuthorize} 做真正的
 * 运行时硬拦截 —— 前者只是声明，后者才拦人。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 期初回填（停窗作业）")
@RestController
@RequestMapping("/stock/s1/backfill")
@ResourcePermission(roles = {"s1_sup"})
public class S1BackfillController {

    @Resource
    private S1BackfillService backfillService;

    @PostMapping("plan")
    @ApiOperation(value = "期初回填试算：出行数核对、差异清单与跳过原因，不写账本")
    @S1HardAuthorize(roles = {"s1_sup"}, desc = "期初回填试算：只读账本与业务真账，不产生任何写入")
    public JsonVO<S1BackfillReport> plan(@RequestParam(required = false) String warehouseCode) {
        return JsonVO.success(backfillService.plan(warehouseCode));
    }

    @PostMapping("apply")
    @ApiOperation(value = "期初回填执行：把业务真账写入账本，必须显式带 confirm=true")
    @S1HardAuthorize(roles = {"s1_sup"}, desc = "期初回填执行：写账本余额与流水，只能在停窗窗口执行")
    public JsonVO<S1BackfillReport> apply(@RequestParam(required = false) String warehouseCode,
                                          @RequestParam(defaultValue = "false") boolean confirm) {
        if (!confirm) {
            S1BackfillReport blocked = new S1BackfillReport();
            blocked.setWarehouseCode(warehouseCode);
            blocked.setMode(S1BackfillReport.MODE_APPLY);
            blocked.setStatus(S1BackfillReport.STATUS_BLOCKED);
            blocked.setBlockedReason("回填会写账本余额，必须显式传 confirm=true 才会执行；"
                    + "请先跑 plan 核对行数与差异清单。");
            return JsonVO.fail(blocked);
        }
        return JsonVO.success(backfillService.apply(warehouseCode));
    }
}
