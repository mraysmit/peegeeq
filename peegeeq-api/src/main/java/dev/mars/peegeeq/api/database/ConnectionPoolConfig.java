package dev.mars.peegeeq.api.database;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;

public class ConnectionPoolConfig {
    private final int minSize;
    private final int maxSize;
    private final Duration maxLifetime;
    private final Duration connectionTimeout;
    private final Duration idleTimeout;

    public ConnectionPoolConfig() {
        this(0, 10, Duration.ofMinutes(30), Duration.ofSeconds(30), Duration.ofMinutes(10));
    }

    @JsonCreator
    public ConnectionPoolConfig(@JsonProperty("minSize") int minSize,
                               @JsonProperty("maxSize") int maxSize,
                               @JsonProperty("maxLifetime") Duration maxLifetime,
                               @JsonProperty("connectionTimeout") Duration connectionTimeout,
                               @JsonProperty("idleTimeout") Duration idleTimeout) {
        this.minSize = minSize;
        this.maxSize = maxSize;
        this.maxLifetime = maxLifetime;
        this.connectionTimeout = connectionTimeout;
        this.idleTimeout = idleTimeout;
    }
    
    /** The reactive pool grows on demand. Null durations inherit their profile values. */
    public void validateForSetup() {
        if (minSize != 0) throw new IllegalArgumentException("poolConfig.minSize must be zero");
        if (maxSize < 1) throw new IllegalArgumentException("poolConfig.maxSize must be positive");
        validateDuration("connectionTimeout", connectionTimeout, false);
        validateDuration("idleTimeout", idleTimeout, true);
        validateDuration("maxLifetime", maxLifetime, false);
    }

    private static void validateDuration(String name, Duration value, boolean zeroAllowed) {
        if (value != null && (value.isNegative() || (!zeroAllowed && value.isZero())
                || value.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0
                || value.getNano() % 1_000_000 != 0)) {
            throw new IllegalArgumentException("Invalid poolConfig." + name + " in milliseconds");
        }
    }

    public int getMinSize() { return minSize; }
    public int getMaxSize() { return maxSize; }
    public Duration getMaxLifetime() { return maxLifetime; }
    public Duration getConnectionTimeout() { return connectionTimeout; }
    public Duration getIdleTimeout() { return idleTimeout; }
}
