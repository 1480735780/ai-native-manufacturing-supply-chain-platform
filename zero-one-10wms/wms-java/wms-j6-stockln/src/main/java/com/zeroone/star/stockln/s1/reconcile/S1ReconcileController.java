package com.zeroone.star.stockln.s1.reconcile;

import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.List;

/**
 * <p>
 * 描述：S1 三方对账的运维入口
 * </p>
 *
 * <p>
 * 端点只做一件事：跑一次对账并把报告返回。报告里同时是差异清单与人工修复单。
 * 解冻必须显式带 {@code confirm=true}——冻结是机器能做的决定，解冻是人的决定。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Api(tags = "S1 三方对账")
@RestController
@RequestMapping("/stock/s1/reconcile")
@ResourcePermission(roles = {"s1_sup"})
public class S1ReconcileController {

    @Resource
    private S1ReconcileService reconcileService;

    @PostMapping("run")
    @ApiOperation(value = "执行一次三方对账：账本 vs 业务真账 vs 在途，漂移即冻结")
    @S1HardAuthorize(roles = {"s1_sup"}, desc = "执行 S1 三方对账：漂移时冻结该仓余额行，confirm=true 才能启动解冻流程")
    public JsonVO<S1ReconcileReport> run(@RequestParam(required = false) String warehouseCode,
                                         @RequestParam(defaultValue = "false") boolean confirm) {
        return JsonVO.success(reconcileService.run(warehouseCode, confirm));
    }

    @GetMapping("status")
    @ApiOperation(value = "查看各仓当前对账状态：是否冻结、覆盖多少余额行、最后一次变动时间")
    public JsonVO<List<S1ReconcileWarehouseStatus>> status() {
        return JsonVO.success(reconcileService.warehouseStatus());
    }
}
