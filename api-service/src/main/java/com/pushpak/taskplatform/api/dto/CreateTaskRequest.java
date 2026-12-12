package com.pushpak.taskplatform.api.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class CreateTaskRequest {
    @NotBlank(message = "taskType is required")
    private String taskType;

    @NotBlank(message = "payload is required")
    private String payload;
}
