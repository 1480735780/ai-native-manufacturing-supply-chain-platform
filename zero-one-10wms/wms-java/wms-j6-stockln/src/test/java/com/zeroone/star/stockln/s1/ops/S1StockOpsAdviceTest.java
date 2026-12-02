package com.zeroone.star.stockln.s1.ops;

import com.zeroone.star.project.vo.JsonVO;
import com.zeroone.star.stockln.s1.backfill.S1BackfillController;
import com.zeroone.star.stockln.s1.reconcile.S1ReconcileController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：库存运维端点的异常语义（400 / 409 / 503）与作用域。
 * </p>
 *
 * <p>
 * 回填与对账的返回值是「能不能安全动账本」的判定。任何一条退化成 HTTP 200，
 * 运维都会把「参数错」「状态不允许」「库没读到」当成「系统认为没事」。
 * </p>
 */
class S1StockOpsAdviceTest {

    private final S1StockOpsAdvice advice = new S1StockOpsAdvice();

    @Test
    @DisplayName("仓库编码为空 / 参数错：400")
    void illegalArgumentBecomesBadRequest() {
        ResponseEntity<JsonVO<Void>> r = advice.handleIllegalArgument(new IllegalArgumentException("warehouseCode 不能为空"));

        assertEquals(400, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(400, r.getBody().getCode());
        assertEquals("warehouseCode 不能为空", r.getBody().getMessage());
    }

    @Test
    @DisplayName("未带 confirm / 仓已冻结：409，不是 500")
    void illegalStateBecomesConflict() {
        ResponseEntity<JsonVO<Void>> r = advice.handleIllegalState(new IllegalStateException("期初回填必须显式 confirm=true"));

        assertEquals(409, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(409, r.getBody().getCode());
    }

    @Test
    @DisplayName("数据库不可用：503，不给出任何「没事」的判定")
    void dataAccessBecomesServiceUnavailable() {
        ResponseEntity<JsonVO<Void>> r = advice.handleDataAccess(new DataAccessResourceFailureException("connect refused"));

        assertEquals(503, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(503, r.getBody().getCode());
        assertTrue(r.getBody().getMessage().startsWith("库存存储暂不可用"));
    }

    @Test
    @DisplayName("HTTP 状态码与 body code 一致")
    void statusCodeMatchesBodyCode() {
        assertEquals(advice.handleIllegalArgument(new IllegalArgumentException("x")).getStatusCode().value(),
                advice.handleIllegalArgument(new IllegalArgumentException("x")).getBody().getCode());
        assertEquals(advice.handleIllegalState(new IllegalStateException("y")).getStatusCode().value(),
                advice.handleIllegalState(new IllegalStateException("y")).getBody().getCode());
    }

    @Test
    @DisplayName("作用域恰为回填与对账两个控制器")
    void adviceScopeCoversExactlyTheTwoOpsControllers() {
        RestControllerAdvice marker = S1StockOpsAdvice.class.getAnnotation(RestControllerAdvice.class);

        assertNotNull(marker, "缺少 @RestControllerAdvice");
        assertEquals(0, marker.basePackages().length);
        List<Class<?>> types = Arrays.asList(marker.assignableTypes());
        assertEquals(2, types.size());
        assertTrue(types.contains(S1BackfillController.class));
        assertTrue(types.contains(S1ReconcileController.class));
    }
}
