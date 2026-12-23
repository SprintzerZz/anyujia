package com.bx.implatform.config.props;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 发送限流配置（Redis 滑动窗口，按用户计数）
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.rate-limit")
public class RateLimitProperties {

    private boolean enabled = true;

    private Rule privateMessage = new Rule(30, 10);

    private Rule groupMessage = new Rule(30, 10);

    private Rule friendAdd = new Rule(20, 3600);

    private Rule messageSync = new Rule(30, 10);

    private Rule groupSync = new Rule(200, 10);

    private Rule messageTail = new Rule(30, 10);

    @Data
    public static class Rule {

        /**
         * 窗口内允许的最大次数
         */
        private int limit;

        private int windowSeconds;

        public Rule() {
        }

        public Rule(int limit, int windowSeconds) {
            this.limit = limit;
            this.windowSeconds = windowSeconds;
        }
    }
}
