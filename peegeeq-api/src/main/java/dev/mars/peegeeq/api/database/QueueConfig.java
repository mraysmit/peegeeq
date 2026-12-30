package dev.mars.peegeeq.api.database;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;

public class QueueConfig {
    private static final Duration DEFAULT_VISIBILITY = Duration.ofSeconds(30);
    private static final Duration DEFAULT_POLLING = Duration.ofSeconds(5);
    private final String queueName;
    private final Duration visibilityTimeout;
    private final int maxRetries;
    private final boolean deadLetterEnabled;
    private final int batchSize;
    private final Duration pollingInterval;
    private final boolean fifoEnabled;
    private final String deadLetterQueueName;
    private final String implementationType;

    /**
     * Backward-compatible constructor without an explicit implementation type.
     * The implementation type is left unset (null), which causes the setup to
     * fall back to the best available factory type at queue-creation time.
     */
    public QueueConfig(@JsonProperty("queueName") String queueName,
                      @JsonProperty("visibilityTimeout") Duration visibilityTimeout,
                      @JsonProperty("maxRetries") int maxRetries,
                      @JsonProperty("deadLetterEnabled") boolean deadLetterEnabled,
                      @JsonProperty("batchSize") int batchSize,
                      @JsonProperty("pollingInterval") Duration pollingInterval,
                      @JsonProperty("fifoEnabled") boolean fifoEnabled,
                      @JsonProperty("deadLetterQueueName") String deadLetterQueueName) {
        this(queueName, visibilityTimeout, maxRetries, deadLetterEnabled, batchSize,
             pollingInterval, fifoEnabled, deadLetterQueueName, null);
    }

    @JsonCreator
    public QueueConfig(@JsonProperty("queueName") String queueName,
                      @JsonProperty("visibilityTimeout") Duration visibilityTimeout,
                      @JsonProperty("maxRetries") int maxRetries,
                      @JsonProperty("deadLetterEnabled") boolean deadLetterEnabled,
                      @JsonProperty("batchSize") int batchSize,
                      @JsonProperty("pollingInterval") Duration pollingInterval,
                      @JsonProperty("fifoEnabled") boolean fifoEnabled,
                      @JsonProperty("deadLetterQueueName") String deadLetterQueueName,
                      @JsonProperty("implementationType") String implementationType) {
        this.queueName = queueName;
        this.visibilityTimeout = visibilityTimeout != null ? visibilityTimeout : DEFAULT_VISIBILITY;
        this.maxRetries = maxRetries;
        this.deadLetterEnabled = deadLetterEnabled;
        this.batchSize = batchSize > 0 ? batchSize : 10;
        this.pollingInterval = pollingInterval != null ? pollingInterval : DEFAULT_POLLING;
        this.fifoEnabled = fifoEnabled;
        this.deadLetterQueueName = deadLetterQueueName;
        this.implementationType = implementationType;
    }

    public String getQueueName() { return queueName; }
    public Duration getVisibilityTimeout() { return visibilityTimeout; }
    public int getMaxRetries() { return maxRetries; }
    public boolean isDeadLetterEnabled() { return deadLetterEnabled; }
    public int getBatchSize() { return batchSize; }
    public Duration getPollingInterval() { return pollingInterval; }
    public boolean isFifoEnabled() { return fifoEnabled; }
    public String getDeadLetterQueueName() { return deadLetterQueueName; }

    /**
     * The requested queue implementation type ("native" or "outbox"), or null when
     * unspecified. When null, the setup falls back to the best available factory type.
     */
    public String getImplementationType() { return implementationType; }

    public static class Builder {
        private String queueName;
        private Duration visibilityTimeout = DEFAULT_VISIBILITY;
        private int maxRetries = 3;
        private boolean deadLetterEnabled = true;
        private int batchSize = 10;
        private Duration pollingInterval = DEFAULT_POLLING;
        private boolean fifoEnabled = false;
        private String deadLetterQueueName;
        private String implementationType;

        public Builder queueName(String queueName) { this.queueName = queueName; return this; }
        public Builder visibilityTimeout(Duration visibilityTimeout) { this.visibilityTimeout = visibilityTimeout; return this; }
        public Builder visibilityTimeoutSeconds(int seconds) { this.visibilityTimeout = Duration.ofSeconds(seconds); return this; }
        public Builder maxRetries(int maxRetries) { this.maxRetries = maxRetries; return this; }
        public Builder deadLetterEnabled(boolean deadLetterEnabled) { this.deadLetterEnabled = deadLetterEnabled; return this; }
        public Builder batchSize(int batchSize) { this.batchSize = batchSize; return this; }
        public Builder pollingInterval(Duration pollingInterval) { this.pollingInterval = pollingInterval; return this; }
        public Builder fifoEnabled(boolean fifoEnabled) { this.fifoEnabled = fifoEnabled; return this; }
        public Builder deadLetterQueueName(String deadLetterQueueName) { this.deadLetterQueueName = deadLetterQueueName; return this; }
        public Builder implementationType(String implementationType) { this.implementationType = implementationType; return this; }

        public QueueConfig build() {
            return new QueueConfig(queueName, visibilityTimeout, maxRetries, deadLetterEnabled,
                                 batchSize, pollingInterval, fifoEnabled, deadLetterQueueName, implementationType);
        }
    }
}
