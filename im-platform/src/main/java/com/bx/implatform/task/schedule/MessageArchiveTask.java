package com.bx.implatform.task.schedule;

import com.bx.implatform.config.props.MessageArchiveProperties;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.time.DateUtils;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.Date;
import java.util.List;

/**
 * 消息冷热归档：把超过保留期的私聊/群聊消息按主键区间分批搬到归档表。
 * 归档表由 CREATE TABLE ... LIKE 创建，列顺序与主表一致，主表加列时归档表必须同步加列。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MessageArchiveTask {

    private static final List<String[]> TABLES = List.of(
            new String[]{"im_private_message", "im_private_message_archive"},
            new String[]{"im_group_message", "im_group_message_archive"});

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final RedissonClient redissonClient;
    private final MessageArchiveProperties props;

    @Scheduled(cron = "${im.message.archive.cron:0 40 3 * * ?}")
    public void run() {
        if (!props.isEnabled()) {
            return;
        }
        if (props.getRetentionDays() <= Constant.MAX_OFFLINE_MESSAGE_DAYS || props.getBatchSize() < 1) {
            log.warn("【定时任务】消息归档配置无效, retentionDays 必须大于 {}, 当前:{}, batchSize:{}",
                    Constant.MAX_OFFLINE_MESSAGE_DAYS, props.getRetentionDays(), props.getBatchSize());
            return;
        }
        RLock lock = redissonClient.getLock(RedisKey.IM_LOCK_MESSAGE_ARCHIVE_TASK);
        if (!lock.tryLock()) {
            return;
        }
        try {
            Date cutoff = DateUtils.addDays(new Date(), -props.getRetentionDays());
            for (String[] table : TABLES) {
                archive(table[0], table[1], cutoff);
            }
        } catch (Exception e) {
            log.error("【定时任务】消息归档异常", e);
        } finally {
            lock.unlock();
        }
    }

    void archive(String source, String target, Date cutoff) {
        List<Long> bound = jdbc.queryForList("SELECT id FROM " + source +
                " WHERE send_time <= ? ORDER BY send_time DESC, id DESC LIMIT 1", Long.class, new Timestamp(cutoff.getTime()));
        Long maxId = jdbc.queryForObject("SELECT MAX(id) FROM " + source, Long.class);
        if (bound.isEmpty() || maxId == null) {
            return;
        }
        // 永远保留主表最大 id 的那一行：MySQL 5.7 重启后会按 MAX(id)+1 重置自增值，表被搬空会导致群消息 id 复用
        long upperId = Math.min(bound.get(0), maxId - 1);
        long start = System.currentTimeMillis();
        long moved = 0;
        for (int i = 0; i < props.getMaxBatchesPerRun(); i++) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM " + source + " WHERE id <= ? ORDER BY id LIMIT ?",
                    Long.class, upperId, props.getBatchSize());
            if (ids.isEmpty()) {
                break;
            }
            long lo = ids.get(0);
            long hi = ids.get(ids.size() - 1);
            Integer deleted = transactionTemplate.execute(status -> {
                // 不用 INSERT IGNORE：它会吞掉截断等错误，导致没写进归档表的行随后被删除
                jdbc.update("INSERT INTO " + target + " SELECT * FROM " + source +
                        " WHERE id BETWEEN ? AND ? ON DUPLICATE KEY UPDATE id = " + target + ".id", lo, hi);
                return jdbc.update("DELETE FROM " + source + " WHERE id BETWEEN ? AND ?", lo, hi);
            });
            moved += deleted == null ? 0 : deleted;
            if (ids.size() < props.getBatchSize()) {
                break;
            }
        }
        if (moved > 0) {
            log.info("【定时任务】消息归档完成, 表:{}, 行数:{}, 截止id:{}, 耗时:{}ms", source, moved, upperId,
                    System.currentTimeMillis() - start);
        }
    }

}
