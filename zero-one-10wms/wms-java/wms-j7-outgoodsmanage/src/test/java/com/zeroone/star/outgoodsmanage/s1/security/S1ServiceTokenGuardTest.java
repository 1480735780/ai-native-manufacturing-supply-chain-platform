package com.zeroone.star.outgoodsmanage.s1.security;

import com.zeroone.star.project.components.jwt.JwtComponent;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.event.S1EventProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S1 只读数据面调用方强校验（M0）单元测试。
 *
 * <p>覆盖三类失败（未登录 / 凭证无效 / 类型与范围不符）与两类成功（服务令牌 / 人类账号），
 * 这些分支正是「有令牌就能读全仓」这类越权问题的实际入口。</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1ServiceTokenGuardTest {

    private static final String TOKEN = "header.payload.signature";

    private UserHolder userHolder;
    private JwtComponent jwtComponent;
    private S1ServiceTokenGuard guard;

    @BeforeEach
    void setUp() {
        userHolder = mock(UserHolder.class);
        jwtComponent = mock(JwtComponent.class);
        S1EventProperties properties = new S1EventProperties();
        // 部署仓默认 W01
        guard = new S1ServiceTokenGuard(userHolder, jwtComponent, properties, "agent_service", "insp_read");
        when(userHolder.getCurrentToken()).thenReturn(TOKEN);
    }

    @Test
    @DisplayName("缺少 Bearer 凭证时返回 401")
    void rejectsMissingToken() {
        when(userHolder.getCurrentToken()).thenReturn(null);

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify(null));

        assertEquals(401, error.getStatus());
        assertTrue(error.getMessage().contains("Authorization"), error.getMessage());
    }

    @Test
    @DisplayName("验签失败时返回 401，不泄露底层异常细节")
    void rejectsInvalidSignature() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenThrow(new Exception("bad signature"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify(null));

        assertEquals(401, error.getStatus());
        assertEquals("凭证无效或已过期", error.getMessage());
    }

    @Test
    @DisplayName("服务令牌范围覆盖部署仓时放行")
    void allowsServiceTokenWithinScope() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"token_use\":\"agent_service\",\"warehouse_scope\":[\"W01\",\"W02\"],\"sub\":\"s1-agent\"}");

        S1ServiceTokenScope scope = guard.verify(null);

        assertTrue(scope.isServiceToken());
        assertEquals("agent_service", scope.getTokenUse());
        assertEquals("W01", scope.getResolvedWarehouse());
        assertEquals("s1-agent", scope.getSubject());
        assertEquals(2, scope.getWarehouses().size());
        assertTrue(scope.getRoles().isEmpty());
    }

    @Test
    @DisplayName("服务令牌请求范围外的仓库时返回 403")
    void rejectsServiceTokenOutsideScope() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"token_use\":\"agent_service\",\"warehouse_scope\":[\"W01\"]}");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify("W09"));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("W09"), error.getMessage());
    }

    @Test
    @DisplayName("服务令牌未声明 warehouse_scope 时一律 403（不允许退化成有令牌即全仓可读）")
    void rejectsServiceTokenWithoutScope() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn("{\"token_use\":\"agent_service\"}");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify(null));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("warehouse_scope"), error.getMessage());
    }

    @Test
    @DisplayName("人类账号持有 insp_read 角色时放行，且不要求 warehouse_scope")
    void allowsHumanWithHumanRole() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"user_name\":\"zhangsan\",\"authorities\":[\"insp_read\"]}");

        S1ServiceTokenScope scope = guard.verify(null);

        assertFalse(scope.isServiceToken());
        assertEquals("zhangsan", scope.getSubject());
        assertEquals("W01", scope.getResolvedWarehouse());
        assertEquals(1, scope.getRoles().size());
    }

    @Test
    @DisplayName("人类账号缺少约定角色时返回 403（纵深防御，网关之外再校验一次）")
    void rejectsHumanWithoutHumanRole() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"user_name\":\"zhangsan\",\"authorities\":[\"cg\"]}");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify(null));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("insp_read"), error.getMessage());
    }

    @Test
    @DisplayName("人类账号请求其它仓时返回 403（没有范围声明就无法证明有权读别的仓）")
    void rejectsHumanAskingForeignWarehouse() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"user_name\":\"zhangsan\",\"authorities\":[\"insp_read\"]}");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify("W02"));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("W02"), error.getMessage());
    }

    @Test
    @DisplayName("令牌用途不是约定的服务令牌值时不按服务令牌处理，避免伪造 token_use 绕过范围校验")
    void doesNotTreatUnknownTokenUseAsServiceToken() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"token_use\":\"agent_auto_exec\",\"warehouse_scope\":[\"W01\"]}");

        // 用途不符 → 走人类分支；没有 authorities 故 403，而不是按 warehouse_scope 放行
        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> guard.verify(null));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("insp_read"), error.getMessage());
    }

    @Test
    @DisplayName("warehouse_scope 大小写不敏感（W01 与 w01 视为同仓）")
    void matchesWarehouseIgnoringCase() throws Exception {
        when(jwtComponent.defaultRsaVerify(TOKEN)).thenReturn(
                "{\"token_use\":\"agent_service\",\"warehouse_scope\":[\"w01\"]}");

        S1ServiceTokenScope scope = guard.verify("W01");

        assertEquals("W01", scope.getResolvedWarehouse());
        assertTrue(scope.isServiceToken());
    }
}
