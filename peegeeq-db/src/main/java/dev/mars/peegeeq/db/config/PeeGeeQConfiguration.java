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
    
    private static final String WAIT_LIMIT = "peegeeq.database.pool.max-wait-queue-size";
    private static final String WAIT_MULTIPLIER = "peegeeq.database.pool.wait-queue-multiplier";

    private static final class Defaults {
        private static final PeeGeeQConfiguration INSTANCE = new PeeGeeQConfiguration("default", new Properties());
    }

    /** The bundled profile for callers without an instance-specific configuration. */
    public static PeeGeeQConfiguration defaults() {
        return Defaults.INSTANCE;
    }

    private final Properties properties;
    private final String profile;
    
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
        merge(properties, normalizedOverrides);
        resolvePlaceholders(this.properties, normalizedOverrides);
        validateConfiguration();
        logger.info("Loaded PeeGeeQ configuration for profile: {} with programmatic overrides", profile);
    }

    private static void merge(Properties target, Properties source) {
        // An explicit limit wins within a source. A higher-priority source can switch modes.
        if (source.containsKey(WAIT_LIMIT)) {
            target.remove(WAIT_MULTIPLIER);
            source.remove(WAIT_MULTIPLIER);
        } else if (source.containsKey(WAIT_MULTIPLIER)) {
            target.remove(WAIT_LIMIT);
        }
        promoteCompatibilityAliasesInSource(source);
        source.forEach((key, value) -> target.setProperty(key.toString(), value.toString()));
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
            merge(props, profileProperties);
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
            } else if ("/peegeeq-default.properties".equals(resourcePath)) {
                throw new IllegalStateException("Missing required configuration " + resourcePath);
            } else {
                logger.debug("Properties file not found: {}", resourcePath);
            }
        } catch (IOException e) {
            logger.error("Failed to load properties from: {}", resourcePath, e);
            throw new IllegalStateException("Failed to load " + resourcePath, e);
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
        if (getString("peegeeq.database.host").isEmpty()) {
            errors.add("Database host is required");
        }
        
        int port = getInt("peegeeq.database.port");
        if (port < 1 || port > 65535) {
            errors.add("Database port must be between 1 and 65535");
        }

        String proxyPort = getString("peegeeq.database.proxy.port").trim();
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
        
        if (getString("peegeeq.database.name").isEmpty()) {
            errors.add("Database name is required");
        }
        
        if (getString("peegeeq.database.username").isEmpty()) {
            errors.add("Database username is required");
        }

        if (getString("peegeeq.database.schema").trim().isEmpty()) {
            errors.add("Database schema is required (peegeeq.database.schema) — PeeGeeQ has no default schema");
        }
        
        if (getString("peegeeq.database.password").isEmpty()) {
            logger.warn("Database password is empty ensure PostgreSQL is configured for trust/peer authentication");
        }
        
        waitQueueSize(adminMaxSize());
        waitQueueSize(poolMaxSize());
        getPipeliningLimit();
        long connectionTimeoutMs = getLong("peegeeq.database.pool.connection-timeout-ms");
        if (connectionTimeoutMs <= 0) {
            errors.add("Connection timeout must be greater than 0ms");
        }

        long idleTimeoutMs = getLong("peegeeq.database.pool.idle-timeout-ms");
        if (idleTimeoutMs < 0) {
            errors.add("Idle timeout must be greater than or equal to 0ms");
        }
        long operation = getLong("peegeeq.database.operation-timeout-ms");
        long statement = getLong("peegeeq.database.statement-timeout-ms");
        long lifetime = getLong("peegeeq.database.pool.max-lifetime-ms");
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
        int maxRetries = getInt("peegeeq.queue.max-retries");
        if (maxRetries < 0) {
            errors.add("Max retries must be non-negative");
        }

        Duration visibilityTimeout = getDuration("peegeeq.queue.visibility-timeout");
        if (visibilityTimeout.toMillis() < 1000) {
            errors.add("Visibility timeout must be at least 1000ms");
        }

        int batchSize = getInt("peegeeq.queue.batch-size");
        if (batchSize < 1 || batchSize > 1000) {
            errors.add("Batch size must be between 1 and 1000");
        }

        // Validate recovery configuration
        boolean recoveryEnabled = getBoolean("peegeeq.queue.recovery.enabled");
        if (recoveryEnabled) {
            Duration processingTimeout = getDuration("peegeeq.queue.recovery.processing-timeout");
            if (processingTimeout.toMillis() < 60000) { // At least 1 minute
                errors.add("Recovery processing timeout must be at least 1 minute");
            }

            Duration checkInterval = getDuration("peegeeq.queue.recovery.check-interval");
            if (checkInterval.toMillis() < 60000) { // At least 1 minute
                errors.add("Recovery check interval must be at least 1 minute");
            }

            // Check interval should be longer than processing timeout to avoid conflicts
            if (checkInterval.toMillis() <= processingTimeout.toMillis()) {
                errors.add("Recovery check interval should be longer than processing timeout");
            }
        }

        // Validate dead consumer detection configuration
        boolean deadConsumerDetectionEnabled = getBoolean("peegeeq.queue.dead-consumer-detection.enabled");
        if (deadConsumerDetectionEnabled) {
            Duration detectionInterval = getDuration("peegeeq.queue.dead-consumer-detection.interval");
            if (detectionInterval.toMillis() < 10000) { // At least 10 seconds
                errors.add("Dead consumer detection interval must be at least 10 seconds");
            }
        }

        // Validate consumer group retry configuration
        boolean consumerGroupRetryEnabled = getBoolean("peegeeq.queue.consumer-group-retry.enabled");
        if (consumerGroupRetryEnabled) {
            Duration retryInterval = getDuration("peegeeq.queue.consumer-group-retry.interval");
            if (retryInterval.toMillis() < 10000) { // At least 10 seconds
                errors.add("Consumer group retry interval must be at least 10 seconds");
            }
        }
    }
    
    private void validateMetricsConfig(List<String> errors) {
        boolean metricsEnabled = getBoolean("peegeeq.metrics.enabled");
        if (metricsEnabled) {
            Duration reportingInterval = getDuration("peegeeq.metrics.reporting-interval", Duration.ofMinutes(1));
            if (reportingInterval.toMillis() < 1000) {
                errors.add("Metrics reporting interval must be at least 1000ms");
            }
            Duration depthCacheInterval = getDuration("peegeeq.metrics.depth-cache-interval");
            if (depthCacheInterval.toMillis() < 1000) {
                errors.add("Metrics depth cache interval must be at least 1000ms");
            }
        }
    }
    
    private void validateCircuitBreakerConfig(List<String> errors) {
        var breaker = getCircuitBreakerConfig();
        if (breaker.isEnabled()) {
            int minimumNumberOfCalls = breaker.getMinimumNumberOfCalls();
            if (minimumNumberOfCalls < 1) {
                errors.add("Circuit breaker minimum number of calls must be at least 1");
            }

            int slidingWindowSize = breaker.getSlidingWindowSize();
            if (slidingWindowSize < minimumNumberOfCalls) {
                errors.add("Circuit breaker sliding window size must be at least the minimum number of calls");
            }

            Duration waitDurationInOpenState = breaker.getWaitDurationInOpenState();
            if (waitDurationInOpenState.toMillis() < 1000) {
                errors.add("Circuit breaker wait duration in open state must be at least 1000ms");
            }

            int permittedCallsInHalfOpenState = breaker.getPermittedCallsInHalfOpenState();
            if (permittedCallsInHalfOpenState < 1) {
                errors.add("Circuit breaker permitted calls in half-open state must be at least 1");
            }

            double failureRateThreshold = breaker.getFailureRateThreshold();
            if (failureRateThreshold <= 0.0 || failureRateThreshold > 100.0) {
                errors.add("Circuit breaker failure rate threshold must be greater than 0 and at most 100");
            }

            double slowCallRateThreshold = breaker.getSlowCallRateThreshold();
            if (slowCallRateThreshold <= 0.0 || slowCallRateThreshold > 100.0) {
                errors.add("Circuit breaker slow call rate threshold must be greater than 0 and at most 100");
            }

            Duration slowCallDurationThreshold = breaker.getSlowCallDurationThreshold();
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
        return properties.containsKey(key) ? getInt(key) : defaultValue;
    }

    public int getInt(String key) {
        String value = getString(key);
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "an integer", e);
        }
    }

    public long getLong(String key, long defaultValue) {
        return properties.containsKey(key) ? getLong(key) : defaultValue;
    }

    public long getLong(String key) {
        String value = getString(key);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "a long integer", e);
        }
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        return properties.containsKey(key) ? getBoolean(key) : defaultValue;
    }

    public boolean getBoolean(String key) {
        String value = getString(key);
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
        return properties.containsKey(key) ? getDuration(key) : defaultValue;
    }

    public Duration getDuration(String key) {
        String value = getString(key);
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
    
    /** Derive a factory configuration without exposing or re-resolving credentials. */
    public PeeGeeQConfiguration forQueue(dev.mars.peegeeq.api.database.QueueConfig queue) {
        return new PeeGeeQConfiguration(this, queue);
    }

    private PeeGeeQConfiguration(PeeGeeQConfiguration source, dev.mars.peegeeq.api.database.QueueConfig queue) {
        profile = source.profile;
        properties = new Properties();
        properties.putAll(source.properties);
        properties.setProperty("peegeeq.queue.max-retries", Integer.toString(queue.getMaxRetries()));
        properties.setProperty("peegeeq.queue.visibility-timeout", queue.getVisibilityTimeout().toString());
        properties.setProperty("peegeeq.queue.polling-interval", queue.getPollingInterval().toString());
        properties.setProperty("peegeeq.queue.batch-size", Integer.toString(queue.getBatchSize()));
        properties.setProperty("peegeeq.queue.dead-letter.enabled", Boolean.toString(queue.isDeadLetterEnabled()));
        validateConfiguration();
    }

    // Specific configuration builders
    public PgConnectionConfig getDatabaseConfig() {
        return new PgConnectionConfig.Builder()
            .host(getEffectiveDatabaseHost())
            .port(getEffectiveDatabasePort())
            .database(getString("peegeeq.database.name"))
            .username(getString("peegeeq.database.username"))
            .password(getString("peegeeq.database.password"))
            .schema(getString("peegeeq.database.schema"))
            .sslEnabled(getBoolean("peegeeq.database.ssl.enabled"))
            .build();
    }

    private String getEffectiveDatabaseHost() {
        String proxyHost = getString("peegeeq.database.proxy.host").trim();
        return proxyHost.isEmpty()
            ? getString("peegeeq.database.host")
            : proxyHost;
    }

    private int getEffectiveDatabasePort() {
        String proxyPort = getString("peegeeq.database.proxy.port").trim();
        return proxyPort.isEmpty()
            ? getInt("peegeeq.database.port")
            : Integer.parseInt(proxyPort);
    }
    
    int poolMaxSize() {
        return positiveInt("peegeeq.database.pool.max-size");
    }

    public int getPipeliningLimit() {
        // A limit of one permits only one outstanding command.
        return getBoolean("peegeeq.database.pipelining.enabled")
            ? positiveInt("peegeeq.database.pipelining.limit") : 1;
    }

    int waitQueueSize(int maxSize) {
        if (properties.containsKey(WAIT_LIMIT)) {
            int limit = getInt(WAIT_LIMIT);
            if (limit < -1) throw invalidValue(WAIT_LIMIT, Integer.toString(limit), "at least -1", null);
            return limit;
        }
        int multiplier = getInt(WAIT_MULTIPLIER);
        long size = (long) maxSize * multiplier;
        if (multiplier < 0 || size > Integer.MAX_VALUE) {
            throw invalidValue(WAIT_MULTIPLIER, Integer.toString(multiplier), "a valid queue multiplier", null);
        }
        return (int) size;
    }

    public PgPoolConfig getPoolConfig() {
        return new PgPoolConfig.Builder(this).build();
    }

    private int adminMaxSize() {
        return positiveInt("peegeeq.database.pool.admin-max-size");
    }

    private int positiveInt(String key) {
        int size = getInt(key);
        if (size < 1) throw invalidValue(key, Integer.toString(size), "positive", null);
        return size;
    }

    public io.vertx.sqlclient.PoolOptions getAdminPoolOptions() {
        return new PgPoolConfig.Builder(this, adminMaxSize()).shared(false)
            .build().toPoolOptions("peegeeq-admin");
    }
    
    public QueueConfig getQueueConfig() {
        return new QueueConfig(
            getInt("peegeeq.queue.max-retries"),
            getDuration("peegeeq.queue.visibility-timeout"),
            getInt("peegeeq.queue.batch-size"),
            getDuration("peegeeq.queue.polling-interval"),
            getBoolean("peegeeq.queue.dead-letter.enabled", true),
            getInt("peegeeq.queue.priority.default", 5),
            getInt("peegeeq.consumer.threads"),
            getBoolean("peegeeq.queue.recovery.enabled"),
            getDuration("peegeeq.queue.recovery.processing-timeout"),
            getDuration("peegeeq.queue.recovery.check-interval"),
            getBoolean("peegeeq.queue.dead-consumer-detection.enabled"),
            getDuration("peegeeq.queue.dead-consumer-detection.interval"),
            getBoolean("peegeeq.queue.consumer-group-retry.enabled"),
            getDuration("peegeeq.queue.consumer-group-retry.interval")
        );
    }

    public NoticeHandlerConfig getNoticeHandlerConfig() {
        return new NoticeHandlerConfig.Builder()
            .peeGeeQInfoLoggingEnabled(getBoolean("peegeeq.notices.info.enabled"))
            .peeGeeQInfoLogLevel(getString("peegeeq.notices.info.level"))
            .otherNoticesLoggingEnabled(getBoolean("peegeeq.notices.other.enabled"))
            .otherNoticesLogLevel(getString("peegeeq.notices.other.level"))
            .metricsEnabled(getBoolean("peegeeq.notices.metrics.enabled"))
            .build();
    }
    
    public MetricsConfig getMetricsConfig() {
        return new MetricsConfig(
            getBoolean("peegeeq.metrics.enabled"),
            getDuration("peegeeq.metrics.reporting-interval", Duration.ofMinutes(1)),
            getDuration("peegeeq.metrics.depth-cache-interval"),
            getString("peegeeq.metrics.instance-id")
        );
    }
    
    public CircuitBreakerConfig getCircuitBreakerConfig() {
        return new CircuitBreakerConfig(
            getBoolean("peegeeq.circuit-breaker.enabled"),
            getInt("peegeeq.circuit-breaker.minimum-number-of-calls"),
            getDuration("peegeeq.circuit-breaker.wait-duration-in-open-state"),
            getInt("peegeeq.circuit-breaker.sliding-window-size"),
            getDouble("peegeeq.circuit-breaker.failure-rate-threshold"),
            getDouble("peegeeq.circuit-breaker.slow-call-rate-threshold"),
            getDuration("peegeeq.circuit-breaker.slow-call-duration-threshold"),
            getInt("peegeeq.circuit-breaker.permitted-calls-in-half-open-state")
        );
    }

    public HealthCheckConfig getHealthCheckConfig() {
        return new HealthCheckConfig(
            getBoolean("peegeeq.health.enabled"),
            getBoolean("peegeeq.health.queue-checks-enabled"),
            getDuration("peegeeq.health.check-interval"),
            getDuration("peegeeq.health.timeout")
        );
    }
    
    private double getDouble(String key) {
        String value = getString(key);
        try {
            double parsed = Double.parseDouble(value);
            if (!Double.isFinite(parsed)) throw invalidValue(key, value, "finite", null);
            return parsed;
        } catch (NumberFormatException e) {
            throw invalidValue(key, value, "a number", e);
        }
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
                defaults().getDouble("peegeeq.circuit-breaker.slow-call-rate-threshold"),
                defaults().getDuration("peegeeq.circuit-breaker.slow-call-duration-threshold"),
                defaults().getInt("peegeeq.circuit-breaker.permitted-calls-in-half-open-state"));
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
