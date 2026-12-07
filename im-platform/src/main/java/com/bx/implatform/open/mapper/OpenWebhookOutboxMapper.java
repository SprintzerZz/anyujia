package com.bx.implatform.open.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.Date;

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
