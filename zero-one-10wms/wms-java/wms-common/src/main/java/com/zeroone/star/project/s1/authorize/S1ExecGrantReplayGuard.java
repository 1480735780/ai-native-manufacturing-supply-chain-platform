package com.zeroone.star.project.s1.authorize;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;

/** S1 ExecGrant 一次性消费。必须与业务方法处于同一事务，业务回滚时 jti 同步回滚。 */
@Component
public class S1ExecGrantReplayGuard {

    private static final String INSERT_SQL =
            "INSERT INTO `s1_exec_grant_used` "
                    + "(`jti`, `execution_id`, `action_code`, `expires_at`) VALUES (?, ?, ?, ?)";

    private final JdbcTemplate jdbcTemplate;

    public S1ExecGrantReplayGuard(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void consume(S1ExecGrantClaims claims) {
        if (claims == null) {
            throw new IllegalArgumentException("S1 ExecGrant claims 不能为 null");
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("S1 ExecGrant 消费必须在业务事务内执行");
        }
        try {
            jdbcTemplate.update(
                    INSERT_SQL,
                    claims.getJti(),
                    claims.getExecutionId(),
                    claims.getActionCode(),
                    java.sql.Timestamp.from(java.time.Instant.ofEpochSecond(claims.getExp())));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant jti 已被使用：" + claims.getJti());
        }
    }
}
