package com.zeroone.star.stockln.s1.idempotency;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * <p>
 * 描述：幂等表与失败表的只读访问
 * </p>
 *
 * <p>
 * 只有两条 SELECT：本切片是**只读对账端点**，"先插后写"的写侧属于 M3 写端点，
 * M3 未放行前不实现。表结构见与它同名的 DDL
 * （{@code migrate_s1_m3_exec_safety.sql}），列名与实体字段靠 {@code AS} 别名对齐，
 * 不开 {@code map-underscore-to-camel-case} 也成立。
 * </p>
 *
 * <p>
 * 索引够用：两张表都以 {@code idempotency_key} 为主键，这两条 SQL 都是主键等值查询。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1IdempotencyMapper {

    @Select("SELECT idempotency_key AS idempotencyKey, service_name AS serviceName, endpoint,"
            + " actor_id AS actorId, request_hash AS requestHash, status,"
            + " response_json AS responseJson, created_at AS createdAt, updated_at AS updatedAt"
            + " FROM s1_idempotency_record WHERE idempotency_key = #{idempotencyKey}")
    S1IdempotencyRecord selectRecord(@Param("idempotencyKey") String idempotencyKey);

    @Select("SELECT idempotency_key AS idempotencyKey, service_name AS serviceName, endpoint,"
            + " error_code AS errorCode, error_message AS errorMessage, created_at AS createdAt"
            + " FROM s1_idempotency_failure_log WHERE idempotency_key = #{idempotencyKey}")
    S1IdempotencyFailure selectFailure(@Param("idempotencyKey") String idempotencyKey);
}
