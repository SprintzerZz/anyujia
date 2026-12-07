package com.boxim.legal.core.mq;

import com.boxim.legal.core.service.LegalAgentTaskService;
import lombok.RequiredArgsConstructor;
import com.bx.imcommon.mq.MQConsumer;
import com.bx.imcommon.mq.MQListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@MQListener(queue = LegalAgentQueue.QUEUE)
public class LegalAgentTaskConsumer extends MQConsumer<String> {
    private final LegalAgentTaskService taskService;

    @Override
    public void onMessage(String taskId) {
        taskService.execute(Long.valueOf(taskId));
    }
}
