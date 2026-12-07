package com.bx.implatform.config.props;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 消息冷热归档配置：主表只保留最近 retentionDays 天的消息，更早的移入 *_archive 表
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.message.archive")
public class MessageArchiveProperties {

    private boolean enabled = true;

    /**
     * 主表保留天数，必须大于离线消息拉取窗口（Constant.MAX_OFFLINE_MESSAGE_DAYS），否则任务不执行
     */
    private int retentionDays = 180;

    /**
     * 每个事务搬迁的行数
     */
    private int batchSize = 1000;

    /**
     * 单次任务每张表最多执行的批次数，避免首次上线时一次搬迁过久
     */
    private int maxBatchesPerRun = 1000;

}
