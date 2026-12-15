package com.aiassistant.config;

import java.time.Duration;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Optional task-entry limits; existing model and resource timeouts stay separate. */
@ConfigurationProperties(prefix = "ai-assistant.task-execution")
public final class TaskExecutionProperties implements InitializingBean {
    private boolean enabled;
    private boolean chatEnabled;
    private Duration timeout = Duration.ofSeconds(60);
    private int workers = 4;
    private int queueCapacity = 16;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isChatEnabled() {
        return chatEnabled;
    }

    public void setChatEnabled(boolean chatEnabled) {
        this.chatEnabled = chatEnabled;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public int getWorkers() {
        return workers;
    }

    public void setWorkers(int workers) {
        this.workers = workers;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public void validate() {
        if (chatEnabled && !enabled) {
            throw new IllegalArgumentException("Chat execution requires task execution enabled");
        }
        if (timeout == null
                || timeout.compareTo(Duration.ofMillis(100)) < 0
                || timeout.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException("Task execution timeout must be 100ms..10m");
        }
        if (workers < 1 || workers > 32) {
            throw new IllegalArgumentException("Task execution workers must be 1..32");
        }
        if (queueCapacity < 0 || queueCapacity > 1024) {
            throw new IllegalArgumentException("Task execution queue-capacity must be 0..1024");
        }
    }

    @Override
    public void afterPropertiesSet() {
        validate();
    }
}
