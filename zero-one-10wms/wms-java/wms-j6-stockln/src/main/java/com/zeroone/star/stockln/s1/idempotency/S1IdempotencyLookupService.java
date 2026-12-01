package com.zeroone.star.stockln.s1.idempotency;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.sql.SQLException;

/**
 * <p>
 * 描述：幂等键的只读对账判定
 * </p>
 *
 * <p>
 * 判定逻辑（{@link #classify}）是纯函数，可以脱库单测；真正碰数据库的只有两次主键等值查询。
 * 把两者分开，是为了让"NOT_FOUND 不等于失败"这条最容易写错的规则能被用例钉死。
 * </p>
 *
 * <p>
 * <b>表不存在时的行为是显式的 503，而不是 NOT_FOUND：</b>表没建的时候，任何键都会查不到，
 * 如果这时返回 {@code NOT_FOUND}，调用方会按契约"带原键重试"——重试到天荒地老，
 * 而且没人知道问题出在没跑迁移。所以这种情况直接拒绝给出判定。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1IdempotencyLookupService {

    /** {@code s1_idempotency_record.idempotency_key} 的列宽。 */
    static final int MAX_KEY_LENGTH = 128;

    @Resource
    private S1IdempotencyMapper idempotencyMapper;

    /**
     * 查一个幂等键的终态。
     *
     * @param idempotencyKey 正向 {@code {exec_id}:{step_seq}} 或补偿 {@code comp:{exec_id}:{step_seq}}
     * @return 判定结果；查不到返回 {@code NOT_FOUND}（已回滚 OR 仍在途）
     * @throws IllegalArgumentException      键为空或超长
     * @throws S1IdempotencyUnavailableException 表不存在（迁移未执行）
     */
    public S1IdempotencyView lookup(String idempotencyKey) {
        String key = normalize(idempotencyKey);
        try {
            S1IdempotencyRecord record = idempotencyMapper.selectRecord(key);
            S1IdempotencyFailure failure = idempotencyMapper.selectFailure(key);
            return classify(key, record, failure);
        } catch (DataAccessException ex) {
            if (isTableMissing(ex)) {
                throw new S1IdempotencyUnavailableException(
                        "幂等表不存在或不可读：请先由 DBA 执行 migrate_s1_m3_exec_safety.sql。"
                                + "在表落地之前，'查不到键'与'表没建'无法区分，端点拒绝返回任何判定。", ex);
            }
            throw ex;
        }
    }

    static String normalize(String raw) {
        String key = raw == null ? "" : raw.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("idempotencyKey 不能为空");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("idempotencyKey 超过 " + MAX_KEY_LENGTH + " 字符上限：" + key.length());
        }
        return key;
    }

    /**
     * 纯判定：幂等表优先，其次失败表，都没有才是 NOT_FOUND。
     *
     * <p>两张表都有行时以幂等表为准——它记录的是这次执行的实际结果，
     * 失败表里的行更可能是早前一次失败后被人工重放成功留下的痕迹。</p>
     */
    static S1IdempotencyView classify(String idempotencyKey,
                                       S1IdempotencyRecord record,
                                       S1IdempotencyFailure failure) {
        if (record != null) {
            return S1IdempotencyView.fromRecord(idempotencyKey, record);
        }
        if (failure != null) {
            return S1IdempotencyView.failedTerminal(idempotencyKey, failure);
        }
        return S1IdempotencyView.notFound(idempotencyKey);
    }

    /**
     * 判断异常链里是否有"表不存在"。MySQL 用 errorCode 1146 / SQLState 42S02 表达，
     * MyBatis 会把原始 {@link SQLException} 包在 {@link DataAccessException} 的 cause 里。
     */
    static boolean isTableMissing(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 8; depth++) {
            if (cursor instanceof SQLException) {
                SQLException sql = (SQLException) cursor;
                if (sql.getErrorCode() == 1146 || "42S02".equals(sql.getSQLState())) {
                    return true;
                }
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
        }
        return false;
    }
}
