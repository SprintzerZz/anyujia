package com.bx.imcommon.mq;

import org.springframework.kafka.listener.BatchListenerFailedException;

import java.util.List;

public abstract class MQConsumer<T> {

    public void onMessage(T data) {
    }

    /**
     * The index in the exception lets the error handler commit the records before the failing one,
     * retry or dead-letter only the failing record, and redeliver the rest.
     */
    public void onMessage(List<T> data) {
        for (int i = 0; i < data.size(); i++) {
            try {
                onMessage(data.get(i));
            } catch (RuntimeException e) {
                throw new BatchListenerFailedException("消息消费失败, queue:" + queueName(), e, i);
            }
        }
    }

    public String queueName() {
        return getClass().getAnnotation(MQListener.class).queue();
    }

    public int retries() {
        return getClass().getAnnotation(MQListener.class).retries();
    }

    public int concurrency() {
        MQListener listener = getClass().getAnnotation(MQListener.class);
        return listener == null ? 0 : listener.concurrency();
    }

    public boolean isReady() {
        return true;
    }
}
