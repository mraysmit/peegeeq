package dev.mars.peegeeq.db.config;

/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import io.vertx.sqlclient.PoolOptions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.Objects;

/**
 * Reactive PostgreSQL pool configuration for Vert.x 5.x.
 *
 * This configuration class is designed specifically for Vert.x reactive pools,
 * using proper Vert.x semantics instead of JDBC/HikariCP concepts.
 *
 * Key differences from JDBC pools:
 * - Uses Duration for timeouts (not long milliseconds)
 * - Includes maxWaitQueueSize to prevent memory exhaustion
 * - Applies the maximum lifetime only when the connection becomes idle
 * - Shared pools work across verticles with matching configurations
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-13
 * @version 2.0
 */
public final class PgPoolConfig {
    private final int maxSize;
    private final int maxWaitQueueSize;
    private final Duration connectionTimeout;
    private final Duration idleTimeout;
    private final Duration maxLifetime;
    private final Duration operationTimeout;
    private final Duration statementTimeout;
    private final boolean shared;

    private PgPoolConfig(Builder builder) {
        this.maxSize = builder.maxSize;
        this.maxWaitQueueSize = builder.maxWaitQueueSize;
        this.connectionTimeout = builder.connectionTimeout;
        this.idleTimeout = builder.idleTimeout;
        this.maxLifetime = builder.maxLifetime;
        this.operationTimeout = builder.operationTimeout;
        this.statementTimeout = builder.statementTimeout;
        this.shared = builder.shared;
    }

    /**
     * Maximum number of connections in the pool.
     * Maps directly to Vert.x PoolOptions.setMaxSize().
     */
    public int getMaxSize() {
        return maxSize;
    }

    /**
     * Maximum number of requests that can wait for a connection.
     * Prevents memory exhaustion under backpressure.
     * Maps directly to Vert.x PoolOptions.setMaxWaitQueueSize().
     */
    public int getMaxWaitQueueSize() {
        return maxWaitQueueSize;
    }

    /**
     * Maximum time to wait for a new connection.
     * Maps directly to Vert.x PoolOptions.setConnectionTimeout().
     */
    public Duration getConnectionTimeout() {
        return connectionTimeout;
    }

    /**
     * Maximum time a connection can remain idle before being closed.
     * Maps directly to Vert.x PoolOptions.setIdleTimeout().
     */
    public Duration getIdleTimeout() {
        return idleTimeout;
    }

    public Duration getMaxLifetime() { return maxLifetime; }
    public Duration getOperationTimeout() { return operationTimeout; }
    public Duration getStatementTimeout() { return statementTimeout; }

    /**
     * Whether the pool should be shared across verticles.
     * When true, verticles with matching pool configurations will share
     * the same underlying connection pool instance.
     */
    public boolean isShared() {
        return shared;
    }

    /** Convert the resolved profile to fresh Vert.x options. Vert.x defaults to seconds. */
    public PoolOptions toPoolOptions(String name) {
        if (Objects.requireNonNull(name, "name").isBlank()) throw new IllegalArgumentException("Blank pool name");
        return new PoolOptions().setName(name).setShared(shared)
            .setMaxSize(maxSize).setMaxWaitQueueSize(maxWaitQueueSize)
            .setConnectionTimeout(Math.toIntExact(connectionTimeout.toMillis()))
            .setConnectionTimeoutUnit(TimeUnit.MILLISECONDS)
            .setIdleTimeout(Math.toIntExact(idleTimeout.toMillis()))
            .setIdleTimeoutUnit(TimeUnit.MILLISECONDS)
            .setMaxLifetime(Math.toIntExact(maxLifetime.toMillis()))
            .setMaxLifetimeUnit(TimeUnit.MILLISECONDS);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PgPoolConfig other)) return false;
        return maxSize == other.maxSize
            && maxWaitQueueSize == other.maxWaitQueueSize
            && shared == other.shared
            && maxLifetime.equals(other.maxLifetime)
            && operationTimeout.equals(other.operationTimeout)
            && statementTimeout.equals(other.statementTimeout)
            && Objects.equals(connectionTimeout, other.connectionTimeout)
            && Objects.equals(idleTimeout, other.idleTimeout);
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxSize, maxWaitQueueSize, connectionTimeout, idleTimeout, shared,
            maxLifetime, operationTimeout, statementTimeout);
    }

    @Override
    public String toString() {
        return "PgPoolConfig{" +
            "maxSize=" + maxSize +
            ", maxWaitQueueSize=" + maxWaitQueueSize +
            ", connectionTimeout=" + connectionTimeout +
            ", idleTimeout=" + idleTimeout +
            ", maxLifetime=" + maxLifetime +
            ", operationTimeout=" + operationTimeout +
            ", statementTimeout=" + statementTimeout +
            ", shared=" + shared +
            '}';
    }

    /**
     * Builder for PgPoolConfig with Vert.x 5.x reactive semantics.
     * Uses production-ready defaults suitable for most applications.
     */
    public static final class Builder {
        private int maxSize;
        private int maxWaitQueueSize;
        private Duration connectionTimeout;
        private Duration idleTimeout;
        private Duration maxLifetime;
        private Duration operationTimeout;
        private Duration statementTimeout;
        private boolean shared;

        public Builder() {
            this(PeeGeeQConfiguration.defaults());
        }

        Builder(PeeGeeQConfiguration config) {
            this(config, config.poolMaxSize());
        }

        Builder(PeeGeeQConfiguration config, int size) {
            maxSize(size);
            maxWaitQueueSize(config.waitQueueSize(size));
            connectionTimeout(Duration.ofMillis(config.getLong("peegeeq.database.pool.connection-timeout-ms")));
            idleTimeout(Duration.ofMillis(config.getLong("peegeeq.database.pool.idle-timeout-ms")));
            maxLifetime(Duration.ofMillis(config.getLong("peegeeq.database.pool.max-lifetime-ms")));
            operationTimeout(Duration.ofMillis(config.getLong("peegeeq.database.operation-timeout-ms")));
            statementTimeout(Duration.ofMillis(config.getLong("peegeeq.database.statement-timeout-ms")));
            shared(config.getBoolean("peegeeq.database.pool.shared"));
        }

        /**
         * Sets the maximum number of connections in the pool.
         * Maps directly to Vert.x PoolOptions.setMaxSize().
         *
         * @param maxSize must be >= 1
         */
        public Builder maxSize(int maxSize) {
            if (maxSize < 1) throw new IllegalArgumentException("maxSize must be >= 1, got: " + maxSize);
            this.maxSize = maxSize;
            return this;
        }

        /**
         * Sets the maximum number of requests that can wait for a connection.
         * Prevents memory exhaustion under backpressure conditions.
         * Maps directly to Vert.x PoolOptions.setMaxWaitQueueSize().
         *
         * <p>Pass {@code -1} for an unbounded wait queue (no cap). Any other
         * negative value is rejected.
         */
        public Builder maxWaitQueueSize(int maxWaitQueueSize) {
            if (maxWaitQueueSize < -1) throw new IllegalArgumentException("maxWaitQueueSize must be >= -1, got: " + maxWaitQueueSize);
            this.maxWaitQueueSize = maxWaitQueueSize;
            return this;
        }

        /**
         * Sets the maximum time to wait for a new connection.
         * Maps directly to Vert.x PoolOptions.setConnectionTimeout().
         */
        public Builder connectionTimeout(Duration connectionTimeout) {
            this.connectionTimeout = milliseconds(connectionTimeout, "connectionTimeout", false);
            return this;
        }

        /**
         * Sets the maximum time a connection can remain idle.
         * Maps directly to Vert.x PoolOptions.setIdleTimeout().
         */
        public Builder idleTimeout(Duration idleTimeout) {
            this.idleTimeout = milliseconds(idleTimeout, "idleTimeout", true);
            return this;
        }

        public Builder maxLifetime(Duration value) {
            maxLifetime = milliseconds(value, "maxLifetime", false);
            return this;
        }

        public Builder operationTimeout(Duration value) {
            operationTimeout = milliseconds(value, "operationTimeout", false);
            return this;
        }

        public Builder statementTimeout(Duration value) {
            statementTimeout = milliseconds(value, "statementTimeout", false);
            return this;
        }

        private static Duration milliseconds(Duration value, String name, boolean allowZero) {
            Objects.requireNonNull(value, name);
            if (value.isNegative() || (!allowZero && value.isZero()) || value.getNano() % 1_000_000 != 0
                    || value.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
                throw new IllegalArgumentException(name + " requires whole milliseconds in the range "
                    + (allowZero ? 0 : 1) + " to " + Integer.MAX_VALUE);
            }
            return value;
        }

        /**
         * Sets whether the pool should be shared across verticles.
         * When true, verticles with matching configurations share the same pool.
         */
        public Builder shared(boolean shared) {
            this.shared = shared;
            return this;
        }

        public PgPoolConfig build() {
            if (statementTimeout.compareTo(operationTimeout) >= 0) {
                throw new IllegalArgumentException("statementTimeout must be shorter than operationTimeout");
            }
            return new PgPoolConfig(this);
        }
    }
}
