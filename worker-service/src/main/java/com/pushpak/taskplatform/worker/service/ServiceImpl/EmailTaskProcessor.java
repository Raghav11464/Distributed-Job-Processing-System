package com.pushpak.taskplatform.worker.service.ServiceImpl;

import org.springframework.stereotype.Service;

import com.pushpak.taskplatform.worker.model.Task;
import com.pushpak.taskplatform.worker.service.TaskProcessor;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class EmailTaskProcessor implements TaskProcessor {

    public static final String FAILURE_TOKEN = "SIMULATE_FAILURE";

    @Override
    public void process(Task task) {
        if (task.getPayload() != null && task.getPayload().toUpperCase().contains(FAILURE_TOKEN)) {
            throw new IllegalStateException("Simulated email delivery failure for task " + task.getId());
        }

        log.info("Sending email for task {} with payload {}", task.getId(), task.getPayload());
        try {
            Thread.sleep(2000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Email task interrupted", exception);
        }
    }
}
