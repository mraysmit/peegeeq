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


import dev.mars.peegeeq.api.database.NoticeHandlerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Comprehensive configuration management for PeeGeeQ.
 * 
 * This class is part of the PeeGeeQ message queue system, providing
 * production-ready PostgreSQL-based message queuing capabilities.
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-13
 * @version 1.0
 */
public class PeeGeeQConfiguration {
    private static final Logger logger = LoggerFactory.getLogger(PeeGeeQConfiguration.class);
    private static final Map<String, String> COMPATIBILITY_ALIASES = Map.of(
        "peegeeq.circuit-breaker.failure-threshold", "peegeeq.circuit-breaker.minimum-number-of-calls",
        "peegeeq.circuit-breaker.wait-duration", "peegeeq.circuit-breaker.wait-duration-in-open-state",
        "peegeeq.circuit-breaker.ring-buffer-size", "peegeeq.circuit-breaker.sliding-window-size",
        "peegeeq.health-check.enabled", "peegeeq.health.enabled",
        "peegeeq.health-check.queue-checks-enabled", "peegeeq.health.queue-checks-enabled",
        "peegeeq.health-check.interval", "peegeeq.health.check-interval",
        "peegeeq.health-check.timeout", "peegeeq.health.timeout"
    );
    
    private final Properties properties;
    private final String profile;
    private final String instanceId;
    
    // The no-arg and single-arg constructors were removed deliberately: the profile is
    // mandatory explicit configuration (no ambient resolution from peegeeq.profile /
    // PEEGEEQ_PROFILE), and configuration is supplied via the Properties overrides
    // argument, never via JVM-global state.

    /**
     * Constructor for programmatic configuration with arbitrary property overrides.
     *
     * <p>Loads the profile defaults (resource files) and
     * then applies every entry in {@code overrides} on top, without writing anything
     * back to {@code System.getProperties()}. This is the correct pattern for tests
     * that run concurrently: each test instance holds its own isolated property set
     * and never races against other threads reading or writing global JVM state.
     *
     * @param profile   the configuration profile to use
     * @param overrides property values that replace the loaded defaults; must not be null
     */
    public PeeGeeQConfiguration(String profile, Properties overrides) {
        this.profile = profile;
        this.properties = loadProperties(profile);
        Properties normalizedOverrides = new Properties();
        normalizedOverrides.putAll(overrides);
        promoteCompatibilityAliasesInSource(normalizedOverrides);
        normalizedOverrides.forEach((key, value) -> properties.setProperty(key.toString(), value.toString()));
        resolvePlaceholders(this.properties, normalizedOverrides);
        this.instanceId = getString("peegeeq.metrics.instance-id",
            "peegeeq-" + UUID.randomUUID().toString().substring(0, 8));
        validateConfiguration();
        logger.info("Loaded PeeGeeQ configuration for profile: {} with programmatic overrides", profile);
    }

    private static void promoteCompatibilityAliasesInSource(Properties source) {
        COMPATIBILITY_ALIASES.forEach((aliasKey, canonicalKey) -> {
            if (!source.containsKey(canonicalKey) && source.containsKey(aliasKey)) {
                source.setProperty(canonicalKey, source.getProperty(aliasKey));
            }
        });
    }

    /**
     * Constructor for programmatic configuration with explicit database settings.
     * This constructor is used internally by PeeGeeQDatabaseSetupService to avoid
     * System property pollution that would cause concurrent setup operations to
     * interfere with each other.
     * 
     * @param profile the configuration profile to use
     * @param dbHost database host
     * @param dbPort database port
     * @param dbName database name
     * @param dbUsername database username
     * @param dbPassword database password
     * @param dbSchema database schema (required — must be non-null and non-blank)
     */
    public PeeGeeQConfiguration(String profile, String dbHost, int dbPort, String dbName,
                                String dbUsername, String dbPassword, String dbSchema) {
        if (dbSchema == null || dbSchema.isBlank()) {
            throw new IllegalArgumentException(
                "dbSchema is required — PeeGeeQ has no default schema");
        }
        this.profile = profile;
        this.properties = loadProperties(profile);

        // Override database properties programmatically without polluting System properties
        properties.setProperty("peegeeq.database.host", dbHost);
        properties.setProperty("peegeeq.database.port", String.valueOf(dbPort));
        properties.setProperty("peegeeq.database.name", dbName);
        properties.setProperty("peegeeq.database.username", dbUsername);
        properties.setProperty("peegeeq.database.password", dbPassword);
        properties.setProperty("peegeeq.database.schema", dbSchema);
        // No overrides: a profile placeholder outside the database keys resolves only to its default.
        resolvePlaceholders(this.properties, new Properties());
        this.instanceId = getString("peegeeq.metrics.instance-id", 
            "peegeeq-" + UUID.randomUUID().toString().substring(0, 8));
        validateConfiguration();
        logger.info("Loaded PeeGeeQ configuration for profile: {} with explicit database config", profile);
    }
    
    // getActiveProfile() was removed deliberately: it resolved the profile from the
    // peegeeq.profile system property / PEEGEEQ_PROFILE env var — ambient channels are
    // not PeeGeeQ configuration. Callers pass the profile explicitly.

    private Properties loadProperties(String profile) {
        Properties props = new Properties();
        
        // Load default properties first
        loadPropertiesFromResource(props, "/peegeeq-default.properties");
        
        // Load profile-specific properties
        if (!"default".equals(profile)) {
            Properties profileProperties = new Properties();
            loadPropertiesFromResource(profileProperties, "/peegeeq-" + profile + ".properties");
            promoteCompatibilityAliasesInSource(profileProperties);
            props.putAll(profileProperties);
        }

        // No PEEGEEQ_* environment-variable sweep: the process environment is ambient state,
        // like system properties, and is not PeeGeeQ configuration. An application that wants
        // environment values copies them into the overrides at its bootstrap boundary.
        return props;
    }
    
    private void loadPropertiesFromResource(Properties props, String resourcePath) {
        try (InputStream is = getClass().getResourceAsStream(resourcePath)) {
            if (is != null) {
                props.load(is);
                logger.debug("Loaded properties from: {}", resourcePath);
            } else {
                logger.debug("Properties file not found: {}", resourcePath);
            }
        } catch (IOException e) {
            logger.warn("Failed to load properties from: {}", resourcePath, e);
        }
    }
    
    /**
     * Resolves {@code ${NAME}} and {@code ${NAME:default}} placeholders in all property values
     * against the overrides passed to the constructor. The process environment and system
     * properties are not read: they are ambient state, not PeeGeeQ configuration. An application
     * that keeps deployment values in environment variables copies them into the overrides at its
     * bootstrap boundary.
     *
     * <ul>
     *   <li>{@code ${NAME}}  replaced by override {@code NAME}; construction FAILS
     *       (IllegalStateException) if the overrides do not define it — a required value must
     *       never flow downstream as a literal.</li>
     *   <li>{@code ${NAME:default}}  replaced by override {@code NAME} when defined,
     *       otherwise by {@code default} (which may be empty).</li>
     * </ul>
     *
     * <p>This is called after all property sources (resource files and programmatic
     * overrides) have been merged, so that placeholders in any source are resolved
     * uniformly.</p>
     */
    private static void resolvePlaceholders(Properties props, Properties overrides) {
        Pattern pattern = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?\\}");
        for (String key : props.stringPropertyNames()) {
            String value = props.getProperty(key);
            if (value == null || !value.contains("${")) {
                continue;
            }
            Matcher matcher = pattern.matcher(value);
            StringBuffer resolved = new StringBuffer();
            while (matcher.find()) {
                String varName = matcher.group(1);
                String defaultVal = matcher.group(2); // null when no ':default' present
                String overrideVal = overrides.getProperty(varName);
                String replacement;
                if (overrideVal != null) {
                    replacement = overrideVal;
                } else if (defaultVal != null) {
                    replacement = defaultVal;
                } else {
                    // Fail fast: passing the literal "${NAME}" downstream is silent
                    // corruption — a missing required value must stop startup
                    throw new IllegalStateException(
                        "Configuration property '" + key + "' references '" + varName
                        + "', which the configuration overrides do not define and which has no default");
                }
                matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(resolved);
            props.setProperty(key, resolved.toString());
        }
    }

    private void validateConfiguration() {
        List<String> errors = new ArrayList<>();
        
        // Database configuration validation
        validateDatabaseConfig(errors);
        
        // Queue configuration validation
        validateQueueConfig(errors);
        
        // Metrics configuration validation
        validateMetricsConfig(errors);
        
        // Circuit breaker configuration validation
        validateCircuitBreakerConfig(errors);
        
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Configuration validation failed: " + String.join(", ", errors));
        }
        
        logger.info("Configuration validation passed");
    }
    
    private void validateDatabaseConfig(List<String> errors) {
        if (getString("peegeeq.database.host", "").isEmpty()) {
            errors.add("Database host is required");
        }
        
        int port = getInt("peegeeq.database.port", 5432);
        if (port < 1 || port > 65535) {
            errors.add("Database port must be between 1 and 65535");
        }

        String proxyPort = getString("peegeeq.database.proxy.port", "").trim();
        if (!proxyPort.isEmpty()) {
            try {
                int parsedProxyPort = Integer.parseInt(proxyPort);
                if (parsedProxyPort < 1 || parsedProxyPort > 65535) {
                    errors.add("Database proxy port must be between 1 and 65535");
                }
            } catch (NumberFormatException e) {
                errors.add("Database proxy port must be an integer between 1 and 65535");
            }
        }
        
        if (getString("peegeeq.database.name", "").isEmpty()) {
            errors.add("Database name is required");
        }
        
        if (getString("peegeeq.database.username", "").isEmpty()) {
            errors.add("Database username is required");
        }

        if (getString("peegeeq.database.schema", "").trim().isEmpty()) {
            errors.add("Database schema is required (peegeeq.database.schema) — PeeGeeQ has no default schema");
        }
        
        if (getString("peegeeq.database.password", "").isEmpty()) {
            logger.warn("Database password is empty ensure PostgreSQL is configured for trust/peer authentication");
        }
        
        long connectionTimeoutMs = getLong("peegeeq.database.pool.connection-timeout-ms", 30000);
        if (connectionTimeoutMs <= 0) {
            errors.add("Connection timeout must be greater than 0ms");
        }

        long idleTimeoutMs = getLong("peegeeq.database.pool.idle-timeout-ms", 600000);
        if (idleTimeoutMs < 0) {
            errors.add("Idle timeout must be greater than or equal to 0ms");
        }
        long operation = getLong("peegeeq.database.operation-timeout-ms", 30000);
        long statement = getLong("peegeeq.database.statement-timeout-ms", 25000);
        long lifetime = getLong("peegeeq.database.pool.max-lifetime-ms", 1800000);
        if (operation <= 0 || statement <= 0 || statement >= operation) {
            errors.add("Database statement timeout must be positive and shorter than the operation timeout");
        }
        if (lifetime <= 0) errors.add("Database pool maximum lifetime must be positive");
        if (connectionTimeoutMs > Integer.MAX_VALUE || idleTimeoutMs > Integer.MAX_VALUE
                || lifetime > Integer.MAX_VALUE || operation > Integer.MAX_VALUE || statement > Integer.MAX_VALUE) {
            errors.add("Database deadlines and pool durations must fit in " + Integer.MAX_VALUE + " milliseconds");
        }
    }
    
    private void validateQueueConfig(List<String> errors) {
        int maxRetries = getInt("peegeeq.queue.max-retries", 3);
        if (maxRetries < 0) {
            errors.add("Max retries must be non-negative");
        }

        Duration visibilityTimeout = getDuration("peegeeq.queue.visibility-timeout", Duration.ofSeconds(30));
        if (visibilityTimeout.toMillis() < 1000) {
            errors.add("Visibility timeout must be at least 1000ms");
        }

        int batchSize = getInt("peegeeq.queue.batch-size", 10);
        if (batchSize < 1 || batchSize > 1000) {
            errors.add("Batch size must be between 1 and 1000");
        }

        // Validate recovery configuration
        boolean recoveryEnabled = getBoolean("peegeeq.queue.recovery.enabled", true);
        if (recoveryEnabled) {
            Duration processingTimeout = getDuration("peegeeq.queue.recovery.processing-timeout", Duration.ofMinutes(5));
            if (processingTimeout.toMillis() < 60000) { // At least 1 minute
                errors.add("Recovery processing timeout must be at least 1 minute");
            }

            Duration checkInterval = getDuration("peegeeq.queue.recovery.check-interval", Duration.ofMinutes(10));
            if (checkInterval.toMillis() < 60000) { // At least 1 minute
                errors.add("Recovery check interval must be at least 1 minute");
            }

            // Check interval should be longer than processing timeout to avoid conflicts
            if (checkInterval.toMillis() <= processingTimeout.toMillis()) {
                errors.add("Recovery check interval should be longer than processing timeout");
            }
        }

        // Validate dead consumer detection configuration
        boolean deadConsumerDetectionEnabled = getBoolean("peegeeq.queue.dead-consumer-detection.enabled", true);
        if (deadConsumerDetectionEnabled) {
            Duration detectionInterval = getDuration("peegeeq.queue.dead-consumer-detection.interval", Duration.ofMinutes(1));
            if (detectionInterval.toMillis() < 10000) { // At least 10 seconds
                errors.add("Dead consumer detection interval must be at least 10 seconds");
            }
        }

        // Validate consumer group retry configuration
        boolean consumerGroupRetryEnabled = getBoolean("peegeeq.queue.consumer-group-retry.enabled", true);
        if (consumerGroupRetryEnabled) {
            Duration retryInterval = getDuration("peegeeq.queue.consumer-group-retry.interval", Duration.ofSeconds(30));
            if (retryInterval.toMillis() < 10000) { // At least 10 seconds
                errors.add("Consumer group retry interval must be at least 10 seconds");
            }
        }
    }
    
    private void validateMetricsConfig(List<String> errors) {
        boolean metricsEnabled = getBoolean("peegeeq.metrics.enabled", true);
        if (metricsEnabled) {
            Duration reportingInterval = getDuration("peegeeq.metrics.reporting-interval", Duration.ofMinutes(1));
            if (reportingInterval.toMillis() < 1000) {
                errors.add("Metrics reporting interval must be at least 1000ms");
            }
            Duration depthCacheInterval = getDuration("peegeeq.metrics.depth-cache-interval", Duration.ofSeconds(5));
            if (depthCacheInterval.toMillis() < 1000) {
                errors.add("Metrics depth cache interval must be at least 1000ms");
            }
        }
    }
    
    private void validateCircuitBreakerConfig(List<String> errors) {
        boolean circuitBreakerEnabled = getBoolean("peegeeq.circuit-breaker.enabled", true);
        if (circuitBreakerEnabled) {
            int minimumNumberOfCalls = getIntWithAlias(
                "peegeeq.circuit-breaker.minimum-number-of-calls",
                "peegeeq.circuit-breaker.failure-threshold", 5);
            if (minimumNumberOfCalls < 1) {
                errors.add("Circuit breaker minimum number of calls must be at least 1");
            }

            int slidingWindowSize = getIntWithAlias(
                "peegeeq.circuit-breaker.sliding-window-size",
                "peegeeq.circuit-breaker.ring-buffer-size", 100);
            if (slidingWindowSize < minimumNumberOfCalls) {
                errors.add("Circuit breaker sliding window size must be at least the minimum number of calls");
            }

            Duration waitDurationInOpenState = getDurationWithAlias(
                "peegeeq.circuit-breaker.wait-duration-in-open-state",
                "peegeeq.circuit-breaker.wait-duration", Duration.ofMinutes(1));
            if (waitDurationInOpenState.toMillis() < 1000) {
                errors.add("Circuit breaker wait duration in open state must be at least 1000ms");
            }

            int permittedCallsInHalfOpenState = getInt(
                "peegeeq.circuit-breaker.permitted-calls-in-half-open-state", 3);
            if (permittedCallsInHalfOpenState < 1) {
                errors.add("Circuit breaker permitted calls in half-open state must be at least 1");
            }

            double failureRateThreshold = getDouble(
                "peegeeq.circuit-breaker.failure-rate-threshold", 50.0);
            if (failureRateThreshold <= 0.0 || failureRateThreshold > 100.0) {
                errors.add("Circuit breaker failure rate threshold must be greater than 0 and at most 100");
            }

            double slowCallRateThreshold = getDouble(
                "peegeeq.circuit-breaker.slow-call-rate-threshold", 100.0);
            if (slowCallRateThreshold <= 0.0 || slowCallRateThreshold > 100.0) {
                errors.add("Circuit breaker slow call rate threshold must be greater than 0 and at most 100");
            }

            Duration slowCallDurationThreshold = getDuration(
                "peegeeq.circuit-breaker.slow-call-duration-threshold", Duration.ofSeconds(60));
            if (slowCallDurationThreshold.isZero() || slowCallDurationThreshold.isNegative()) {
                errors.add("Circuit breaker slow call duration threshold must be greater than 0");
            }
        }
    }
    
    // Configuration getters with defaults and validation
    public String getString(String key, String defaultValue) {
        return properties.getProperty(key, defaultValue);
    }
    
    public String getString(String key) {
        String value = properties.getProperty(key);
        if (value == null) {
            throw new IllegalArgumentException("Required configuration property not found: " + key);
        }
        return value;
    }
    
    public int getInt(String key, int defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "an integer", e);
        }
    }

    public long getLong(String key, long defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "a long integer", e);
        }
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        // Boolean.parseBoolean reads every value other than "true" as false, so "yes" or a
        // mistyped "ture" switched a feature off without a trace.
        if ("true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        if ("false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        throw invalidValue(key, value, "true or false", null);
    }

    public Duration getDuration(String key, Duration defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Duration.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw invalidValue(key, value, "an ISO-8601 duration such as PT30S", e);
        }
    }

    /**
     * An invalid configured value stops the configuration. It is never replaced by the default:
     * the system would then run with a setting the operator did not write (finding 7).
     */
    private static IllegalArgumentException invalidValue(String key, String value, String expected, Exception cause) {
        return new IllegalArgumentException("Configuration property '" + key + "' must be " + expected
                + ", got '" + value + "'", cause);
    }
    
    // Specific configuration builders
    public PgConnectionConfig getDatabaseConfig() {
        return new PgConnectionConfig.Builder()
            .host(getEffectiveDatabaseHost())
            .port(getEffectiveDatabasePort())
            .database(getString("peegeeq.database.name", "peegeeq"))
            .username(getString("peegeeq.database.username", "peegeeq"))
            .password(getString("peegeeq.database.password", ""))
            .schema(getString("peegeeq.database.schema", null))
            .sslEnabled(getBoolean("peegeeq.database.ssl.enabled", false))
            .build();
    }

    private String getEffectiveDatabaseHost() {
        String proxyHost = getString("peegeeq.database.proxy.host", "").trim();
        return proxyHost.isEmpty()
            ? getString("peegeeq.database.host", "localhost")
            : proxyHost;
    }

    private int getEffectiveDatabasePort() {
        String proxyPort = getString("peegeeq.database.proxy.port", "").trim();
        return proxyPort.isEmpty()
            ? getInt("peegeeq.database.port", 5432)
            : Integer.parseInt(proxyPort);
    }
    
    public PgPoolConfig getPoolConfig() {
        return new PgPoolConfig.Builder()
            .maxSize(getInt("peegeeq.database.pool.max-size", 32))
            .maxWaitQueueSize(getInt("peegeeq.database.pool.max-wait-queue-size", 128))
            .connectionTimeout(java.time.Duration.ofMillis(getLong("peegeeq.database.pool.connection-timeout-ms", 30000)))
            .idleTimeout(java.time.Duration.ofMillis(getLong("peegeeq.database.pool.idle-timeout-ms", 600000)))
            .maxLifetime(Duration.ofMillis(getLong("peegeeq.database.pool.max-lifetime-ms", 1800000)))
            .operationTimeout(Duration.ofMillis(getLong("peegeeq.database.operation-timeout-ms", 30000)))
            .statementTimeout(Duration.ofMillis(getLong("peegeeq.database.statement-timeout-ms", 25000)))
            .shared(getBoolean("peegeeq.database.pool.shared", true))
            .build();
    }
    
    public QueueConfig getQueueConfig() {
        return new QueueConfig(
            getInt("peegeeq.queue.max-retries", 3),
            getDuration("peegeeq.queue.visibility-timeout", Duration.ofSeconds(30)),
            getInt("peegeeq.queue.batch-size", 10),
            getDuration("peegeeq.queue.polling-interval", Duration.ofSeconds(5)),
            getBoolean("peegeeq.queue.dead-letter.enabled", true),
            getInt("peegeeq.queue.priority.default", 5),
            getInt("peegeeq.consumer.threads", 1),
            getBoolean("peegeeq.queue.recovery.enabled", true),
            getDuration("peegeeq.queue.recovery.processing-timeout", Duration.ofMinutes(5)),
            getDuration("peegeeq.queue.recovery.check-interval", Duration.ofMinutes(10)),
            getBoolean("peegeeq.queue.dead-consumer-detection.enabled", true),
            getDuration("peegeeq.queue.dead-consumer-detection.interval", Duration.ofMinutes(1)),
            getBoolean("peegeeq.queue.consumer-group-retry.enabled", true),
            getDuration("peegeeq.queue.consumer-group-retry.interval", Duration.ofSeconds(30))
        );
    }

    public NoticeHandlerConfig getNoticeHandlerConfig() {
        return new NoticeHandlerConfig.Builder()
            .peeGeeQInfoLoggingEnabled(getBoolean("peegeeq.notices.info.enabled", true))
            .peeGeeQInfoLogLevel(getString("peegeeq.notices.info.level", "INFO"))
            .otherNoticesLoggingEnabled(getBoolean("peegeeq.notices.other.enabled", false))
            .otherNoticesLogLevel(getString("peegeeq.notices.other.level", "DEBUG"))
            .metricsEnabled(getBoolean("peegeeq.notices.metrics.enabled", true))
            .build();
    }
    
    public MetricsConfig getMetricsConfig() {
        return new MetricsConfig(
            getBoolean("peegeeq.metrics.enabled", true),
            getDuration("peegeeq.metrics.reporting-interval", Duration.ofMinutes(1)),
            getDuration("peegeeq.metrics.depth-cache-interval", Duration.ofSeconds(5)),
            instanceId
        );
    }
    
    public CircuitBreakerConfig getCircuitBreakerConfig() {
        return new CircuitBreakerConfig(
            getBoolean("peegeeq.circuit-breaker.enabled", true),
            getIntWithAlias("peegeeq.circuit-breaker.minimum-number-of-calls",
                "peegeeq.circuit-breaker.failure-threshold", 5),
            getDurationWithAlias("peegeeq.circuit-breaker.wait-duration-in-open-state",
                "peegeeq.circuit-breaker.wait-duration", Duration.ofMinutes(1)),
            getIntWithAlias("peegeeq.circuit-breaker.sliding-window-size",
                "peegeeq.circuit-breaker.ring-buffer-size", 100),
            getDouble("peegeeq.circuit-breaker.failure-rate-threshold", 50.0),
            getDouble("peegeeq.circuit-breaker.slow-call-rate-threshold", 100.0),
            getDuration("peegeeq.circuit-breaker.slow-call-duration-threshold", Duration.ofSeconds(60)),
            getInt("peegeeq.circuit-breaker.permitted-calls-in-half-open-state", 3)
        );
    }

    public HealthCheckConfig getHealthCheckConfig() {
        return new HealthCheckConfig(
            getBooleanWithAlias("peegeeq.health.enabled", "peegeeq.health-check.enabled", true),
            getBooleanWithAlias("peegeeq.health.queue-checks-enabled",
                "peegeeq.health-check.queue-checks-enabled", true),
            getDurationWithAlias("peegeeq.health.check-interval",
                "peegeeq.health-check.interval", Duration.ofSeconds(30)),
            getDurationWithAlias("peegeeq.health.timeout",
                "peegeeq.health-check.timeout", Duration.ofSeconds(5))
        );
    }
    
    private double getDouble(String key, double defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "a number", e);
        }
    }

    private int getIntWithAlias(String canonicalKey, String aliasKey, int defaultValue) {
        return properties.containsKey(canonicalKey)
            ? getInt(canonicalKey, defaultValue)
            : getInt(aliasKey, defaultValue);
    }

    private Duration getDurationWithAlias(String canonicalKey, String aliasKey, Duration defaultValue) {
        return properties.containsKey(canonicalKey)
            ? getDuration(canonicalKey, defaultValue)
            : getDuration(aliasKey, defaultValue);
    }

    private boolean getBooleanWithAlias(String canonicalKey, String aliasKey, boolean defaultValue) {
        return properties.containsKey(canonicalKey)
            ? getBoolean(canonicalKey, defaultValue)
            : getBoolean(aliasKey, defaultValue);
    }
    
    // Configuration data classes
    public static class QueueConfig {
        private final int maxRetries;
        private final Duration visibilityTimeout;
        private final int batchSize;
        private final Duration pollingInterval;
        private final boolean deadLetterEnabled;
        private final int defaultPriority;
        private final int consumerThreads;
        private final boolean recoveryEnabled;
        private final Duration recoveryProcessingTimeout;
        private final Duration recoveryCheckInterval;
        private final boolean deadConsumerDetectionEnabled;
        private final Duration deadConsumerDetectionInterval;
        private final boolean consumerGroupRetryEnabled;
        private final Duration consumerGroupRetryInterval;

        public QueueConfig(int maxRetries, Duration visibilityTimeout, int batchSize,
                          Duration pollingInterval, boolean deadLetterEnabled, int defaultPriority,
                          int consumerThreads, boolean recoveryEnabled, Duration recoveryProcessingTimeout,
                          Duration recoveryCheckInterval, boolean deadConsumerDetectionEnabled,
                          Duration deadConsumerDetectionInterval,
                          boolean consumerGroupRetryEnabled, Duration consumerGroupRetryInterval) {
            this.maxRetries = maxRetries;
            this.visibilityTimeout = visibilityTimeout;
            this.batchSize = batchSize;
            this.pollingInterval = pollingInterval;
            this.deadLetterEnabled = deadLetterEnabled;
            this.defaultPriority = defaultPriority;
            this.consumerThreads = Math.max(1, consumerThreads); // Ensure at least 1 thread
            this.recoveryEnabled = recoveryEnabled;
            this.recoveryProcessingTimeout = recoveryProcessingTimeout;
            this.recoveryCheckInterval = recoveryCheckInterval;
            this.deadConsumerDetectionEnabled = deadConsumerDetectionEnabled;
            this.deadConsumerDetectionInterval = deadConsumerDetectionInterval;
            this.consumerGroupRetryEnabled = consumerGroupRetryEnabled;
            this.consumerGroupRetryInterval = consumerGroupRetryInterval;
        }
        
        public int getMaxRetries() { return maxRetries; }
        public Duration getVisibilityTimeout() { return visibilityTimeout; }
        public int getBatchSize() { return batchSize; }
        public Duration getPollingInterval() { return pollingInterval; }
        public boolean isDeadLetterEnabled() { return deadLetterEnabled; }
        public int getDefaultPriority() { return defaultPriority; }
        public int getConsumerThreads() { return consumerThreads; }
        public boolean isRecoveryEnabled() { return recoveryEnabled; }
        public Duration getRecoveryProcessingTimeout() { return recoveryProcessingTimeout; }
        public Duration getRecoveryCheckInterval() { return recoveryCheckInterval; }
        public boolean isDeadConsumerDetectionEnabled() { return deadConsumerDetectionEnabled; }
        public Duration getDeadConsumerDetectionInterval() { return deadConsumerDetectionInterval; }
        public boolean isConsumerGroupRetryEnabled() { return consumerGroupRetryEnabled; }
        public Duration getConsumerGroupRetryInterval() { return consumerGroupRetryInterval; }
    }
    
    public static class MetricsConfig {
        private final boolean enabled;
        private final Duration reportingInterval;
        private final Duration depthCacheInterval;
        private final String instanceId;
        
        public MetricsConfig(boolean enabled, Duration reportingInterval,
                           Duration depthCacheInterval, String instanceId) {
            this.enabled = enabled;
            this.reportingInterval = reportingInterval;
            this.depthCacheInterval = depthCacheInterval;
            this.instanceId = instanceId;
        }
        
        public boolean isEnabled() { return enabled; }
        public Duration getReportingInterval() { return reportingInterval; }
        public Duration getDepthCacheInterval() { return depthCacheInterval; }
        public String getInstanceId() { return instanceId; }
    }
    
    public static class CircuitBreakerConfig {
        private final boolean enabled;
        private final int minimumNumberOfCalls;
        private final Duration waitDurationInOpenState;
        private final int slidingWindowSize;
        private final double failureRateThreshold;
        private final double slowCallRateThreshold;
        private final Duration slowCallDurationThreshold;
        private final int permittedCallsInHalfOpenState;
        
        public CircuitBreakerConfig(boolean enabled, int failureThreshold, Duration waitDuration,
                                  int ringBufferSize, double failureRateThreshold) {
            this(enabled, failureThreshold, waitDuration, ringBufferSize, failureRateThreshold,
                100.0, Duration.ofSeconds(60), 3);
        }

        public CircuitBreakerConfig(boolean enabled, int minimumNumberOfCalls,
                                  Duration waitDurationInOpenState, int slidingWindowSize,
                                  double failureRateThreshold, double slowCallRateThreshold,
                                  Duration slowCallDurationThreshold,
                                  int permittedCallsInHalfOpenState) {
            this.enabled = enabled;
            this.minimumNumberOfCalls = minimumNumberOfCalls;
            this.waitDurationInOpenState = waitDurationInOpenState;
            this.slidingWindowSize = slidingWindowSize;
            this.failureRateThreshold = failureRateThreshold;
            this.slowCallRateThreshold = slowCallRateThreshold;
            this.slowCallDurationThreshold = slowCallDurationThreshold;
            this.permittedCallsInHalfOpenState = permittedCallsInHalfOpenState;
        }
        
        public boolean isEnabled() { return enabled; }
        public int getMinimumNumberOfCalls() { return minimumNumberOfCalls; }
        public Duration getWaitDurationInOpenState() { return waitDurationInOpenState; }
        public int getSlidingWindowSize() { return slidingWindowSize; }
        public double getFailureRateThreshold() { return failureRateThreshold; }
        public double getSlowCallRateThreshold() { return slowCallRateThreshold; }
        public Duration getSlowCallDurationThreshold() { return slowCallDurationThreshold; }
        public int getPermittedCallsInHalfOpenState() { return permittedCallsInHalfOpenState; }

        /** @deprecated use {@link #getMinimumNumberOfCalls()} */
        @Deprecated
        public int getFailureThreshold() { return minimumNumberOfCalls; }

        /** @deprecated use {@link #getWaitDurationInOpenState()} */
        @Deprecated
        public Duration getWaitDuration() { return waitDurationInOpenState; }

        /** @deprecated use {@link #getSlidingWindowSize()} */
        @Deprecated
        public int getRingBufferSize() { return slidingWindowSize; }
    }

    public static class HealthCheckConfig {
        private final boolean enabled;
        private final boolean queueChecksEnabled;
        private final Duration interval;
        private final Duration timeout;

        public HealthCheckConfig(boolean enabled, boolean queueChecksEnabled, Duration interval, Duration timeout) {
            this.enabled = enabled;
            this.queueChecksEnabled = queueChecksEnabled;
            this.interval = interval;
            this.timeout = timeout;
        }

        public boolean isEnabled() { return enabled; }
        public boolean isQueueChecksEnabled() { return queueChecksEnabled; }
        public Duration getInterval() { return interval; }
        public Duration getTimeout() { return timeout; }
    }

    public String getProfile() { return profile; }
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "peegeeq.database.password",
            "peegeeq.database.username",
            "peegeeq.database.host",
            "peegeeq.database.port",
            "peegeeq.database.proxy.host",
            "peegeeq.database.proxy.port"
    );

    public Properties getProperties() {
        Properties copy = new Properties();
        properties.forEach((k, v) -> {
            String key = k.toString();
            copy.setProperty(key, SENSITIVE_KEYS.contains(key) ? "****" : v.toString());
        });
        return copy;
    }
}
