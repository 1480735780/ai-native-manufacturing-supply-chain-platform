package com.zeroone.star.outgoodsmanage.s1.security;

import lombok.Builder;
import lombok.Data;

import java.io.Serializable;
import java.util.Collections;
import java.util.List;

/**
 * <p>
 * 描述：S1 只读数据面调用方的解析结果（M0）
 * </p>
 *
 * <p>
 * 只是「本次请求被判定为哪一类调用方、以及允许读哪个仓」的载体，不承载任何权限决策逻辑——
 * 决策在 {@link S1ServiceTokenGuard} 里一次做完，调用方只看结果。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@Builder
public class S1ServiceTokenScope implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 令牌主体（{@code sub} / {@code user_name}），仅用于日志与回显，不参与鉴权判断。 */
    private String subject;

    /** 令牌用途（{@code token_use}）；人类令牌为 null。 */
    private String tokenUse;

    /** 是否为服务令牌（{@code token_use} 命中配置的期望值）。 */
    private boolean serviceToken;

    /** 服务令牌声明的仓库范围（{@code warehouse_scope}）；人类令牌为空列表。 */
    @Builder.Default
    private List<String> warehouses = Collections.emptyList();

    /** 本次请求实际生效的仓库（请求参数指定，或回落到部署配置）。 */
    private String resolvedWarehouse;

    /** 人类令牌的角色列表（{@code authorities}），仅用于日志排障。 */
    @Builder.Default
    private List<String> roles = Collections.emptyList();
}
