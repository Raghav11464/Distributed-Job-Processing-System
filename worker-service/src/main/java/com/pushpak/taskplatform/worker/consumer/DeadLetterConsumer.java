package com.pushpak.taskplatform.worker.consumer;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.pushpak.taskplatform.worker.config.RabbitMQConfig;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class DeadLetterConsumer {

    @RabbitListener(queues = RabbitMQConfig.DLQ)
    public void onDeadLetter(Long taskId) {
        log.error("Task {} reached the dead-letter queue after retries were exhausted. Status in MySQL is FAILED.",
                taskId);
    }
}
