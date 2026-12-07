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
}
