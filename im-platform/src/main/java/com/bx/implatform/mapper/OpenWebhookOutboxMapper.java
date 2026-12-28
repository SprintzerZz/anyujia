package com.bx.implatform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Date;

/**
 * 共享事务 Outbox Mapper（位于基础扫描包 com.bx.implatform.mapper，
 * 不受 open-platform.enabled 开关限制，供内部业务 Outbox 与开放平台 Webhook 复用）。
 */
public interface OpenWebhookOutboxMapper extends BaseMapper<OpenWebhookOutbox> {

    @Update("""
            UPDATE open_webhook_outbox
            SET status = 3, claim_token = #{claimToken}, lease_until = #{leaseUntil}, updated_time = #{now}
            WHERE id = #{id} AND status = 0 AND next_retry_at <= #{now}
            """)
    int claim(@Param("id") Long id,
              @Param("claimToken") String claimToken,
              @Param("now") Date now,
              @Param("leaseUntil") Date leaseUntil);

    /**
     * 按 (client_id, conv_key) 在数据库侧原子校验无更早未完成事件后执行 CAS 抢占，
     * 避免其他会话积压超过固定 LIMIT 时破坏同会话保序。
     */
    @Update("""
            UPDATE open_webhook_outbox
            SET status = 3, claim_token = #{claimToken}, lease_until = #{leaseUntil}, updated_time = #{now}
            WHERE id = #{id}
              AND client_id = #{clientId}
              AND status = 0
              AND next_retry_at <= #{now}
              AND NOT EXISTS (
                  SELECT 1 FROM (
                      SELECT id FROM open_webhook_outbox
                      WHERE client_id = #{clientId}
                        AND conv_key = #{convKey}
                        AND status IN (0, 3)
                        AND id < #{id}
                      LIMIT 1
                  ) AS prev_unfinished
              )
            """)
    int claimOrderedByConv(@Param("id") Long id,
                           @Param("clientId") String clientId,
                           @Param("convKey") String convKey,
                           @Param("claimToken") String claimToken,
                           @Param("now") Date now,
                           @Param("leaseUntil") Date leaseUntil);

    @Select("""
            SELECT COUNT(1) FROM open_webhook_outbox
            WHERE client_id = #{clientId}
              AND conv_key = #{convKey}
              AND status IN (0, 3)
              AND id < #{currentId}
            """)
    int countEarlierUnfinishedByConv(@Param("clientId") String clientId,
                                     @Param("convKey") String convKey,
                                     @Param("currentId") Long currentId);

    @Update("""
            UPDATE open_webhook_outbox
            SET status = 1, claim_token = '', lease_until = NULL, last_error = '', updated_time = #{now}
            WHERE id = #{id} AND status = 3 AND claim_token = #{claimToken}
            """)
    int markSent(@Param("id") Long id,
                 @Param("claimToken") String claimToken,
                 @Param("now") Date now);

    @Update("""
            UPDATE open_webhook_outbox
            SET status = 0, claim_token = '', lease_until = NULL,
                retry_count = #{retryCount}, next_retry_at = #{nextRetryAt},
                last_error = #{lastError}, updated_time = #{now}
            WHERE id = #{id} AND status = 3 AND claim_token = #{claimToken}
            """)
    int markRetry(@Param("id") Long id,
                  @Param("claimToken") String claimToken,
                  @Param("retryCount") int retryCount,
                  @Param("nextRetryAt") Date nextRetryAt,
                  @Param("lastError") String lastError,
                  @Param("now") Date now);

    @Update("""
            UPDATE open_webhook_outbox
            SET status = 2, claim_token = '', lease_until = NULL,
                retry_count = #{retryCount}, last_error = #{lastError}, updated_time = #{now}
            WHERE id = #{id} AND status = 3 AND claim_token = #{claimToken}
            """)
    int markDead(@Param("id") Long id,
                 @Param("claimToken") String claimToken,
                 @Param("retryCount") int retryCount,
                 @Param("lastError") String lastError,
                 @Param("now") Date now);

    @Update("""
            UPDATE open_webhook_outbox
            SET status = 0, claim_token = '', lease_until = NULL, updated_time = #{now}
            WHERE status = 3 AND lease_until IS NOT NULL AND lease_until <= #{now}
            """)
    int reclaimExpired(@Param("now") Date now);
}
