package com.bx.imcommon.mq;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface MQListener {
    String queue();

    /** Redelivery attempts before a record goes to the DLQ; use 0 for non-idempotent consumers. */
    int retries() default 2;

    /**
     * Consumer concurrency for ConcurrentMessageListenerContainer.
     * 0 means auto-resolve from im.kafka.*-consumer-concurrency, capped at the topic's partition count.
     */
    int concurrency() default 0;
}
