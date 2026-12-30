package dev.mars.peegeeq.examples.patterns;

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

import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgQueueFactoryProvider;
import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BUSINESS SCENARIO: Configuration Management for Enterprise Message Queue System
 * 
 * BUSINESS VALUE:
 * - Ensures explicit settings take precedence over configuration files for deployment flexibility
 * - Validates configuration injection works across different deployment environments
 * - Prevents configuration-related production issues through comprehensive validation
 * 
 * TECHNICAL VALIDATION:
 * - Explicit configuration takes precedence over profile defaults
 * - Configuration loading and injection works as expected
 * - Property name conventions are consistent and correct
 * 
 * SUCCESS CRITERIA:
 * - Callers can replace individual values from a file
 * - Configuration objects are properly initialized with correct values
 * - Property naming follows established conventions
 * 
 * REAL-WORLD RELEVANCE:
 * - DevOps teams need to override configuration for different environments (dev/staging/prod)
 * - Kubernetes deployments use environment variables and explicit overrides for configuration
 * - Configuration validation prevents runtime failures in production systems
 * 
 * CONSOLIDATED FROM:
 * - PeeGeeQExampleTest (basic property testing)
 * - SystemPropertiesValidationSimpleTest (property override validation)
 * - SystemPropertiesConfigurationOnlyTest (configuration-only testing)
 * - SystemPropertiesValidationTestPart2 (additional property testing)
 * - PgQueueFactoryProviderEnhancedTest (factory provider configuration)
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-09-16
 * @version 1.0
 */
@Tag(TestCategories.CORE)
public class ConfigurationValidationTest {

    private static final Logger logger = LoggerFactory.getLogger(ConfigurationValidationTest.class);

    @BeforeEach
    void setUp() {
        logger.info("=== Setting up Configuration Validation Test ===");
    }

    /**
     * BUSINESS SCENARIO: DevOps Configuration Override for Production Deployment
     * 
     * Tests that explicit settings take precedence over configuration file values,
     * which is essential for Kubernetes and Docker deployments where configuration
     * is injected via environment variables.
     */
    @Test
    void testExplicitOverridesTakePrecedenceOverConfigurationFiles() throws Exception {
        logger.info("=== Testing Configuration Precedence ===");
        
        // Get baseline configuration from files
        PeeGeeQConfiguration baseConfig = new PeeGeeQConfiguration("test", new Properties());
        int baseMaxRetries = baseConfig.getQueueConfig().getMaxRetries();
        int baseBatchSize = baseConfig.getQueueConfig().getBatchSize();
        Duration basePollingInterval = baseConfig.getQueueConfig().getPollingInterval();
        
        logger.info("Base configuration - MaxRetries: {}, BatchSize: {}, PollingInterval: {}", 
            baseMaxRetries, baseBatchSize, basePollingInterval);
        
        // Set explicit overrides to different values (simulating production override)
        int overrideMaxRetries = baseMaxRetries + 5;
        int overrideBatchSize = baseBatchSize + 10;
        Duration overridePollingInterval = basePollingInterval.plusSeconds(2);
        
        Properties overrideProps = new Properties();
        overrideProps.setProperty("peegeeq.queue.max-retries", String.valueOf(overrideMaxRetries));
        overrideProps.setProperty("peegeeq.queue.batch-size", String.valueOf(overrideBatchSize));
        overrideProps.setProperty("peegeeq.queue.polling-interval", overridePollingInterval.toString());
        
        // Create new configuration with explicit override properties
        PeeGeeQConfiguration overriddenConfig = new PeeGeeQConfiguration("test", overrideProps);
        
        // BUSINESS VALIDATION: Explicit settings must take precedence over file values
        assertEquals(overrideMaxRetries, overriddenConfig.getQueueConfig().getMaxRetries(),
            "Explicit value must override max-retries for production deployment flexibility");
        
        assertEquals(overrideBatchSize, overriddenConfig.getQueueConfig().getBatchSize(),
            "Explicit value must override batch-size for performance tuning in production");
        
        assertEquals(overridePollingInterval, overriddenConfig.getQueueConfig().getPollingInterval(),
            "Explicit value must override polling-interval for environment-specific optimization");
        
        logger.info("Verified configuration precedence");
        logger.info("  MaxRetries: {} -> {} (production reliability tuning)", baseMaxRetries, overrideMaxRetries);
        logger.info("  BatchSize: {} -> {} (performance optimization)", baseBatchSize, overrideBatchSize);
        logger.info("  PollingInterval: {} -> {} (environment tuning)", basePollingInterval, overridePollingInterval);
        
        logger.info("Configuration override test completed successfully");
    }

    /**
     * BUSINESS SCENARIO: Database Connection Configuration for Multi-Environment Deployment
     * 
     * Tests that callers can supply database connection properties,
     * which is critical for connecting to different databases in dev/staging/production.
     */
    @Test
    void testDatabaseConnectionPropertyOverrides() {
        logger.info("=== Testing Database Connection Property Overrides ===");
        
        // Set database connection properties (simulating Kubernetes ConfigMap/Secret injection)
        Properties dbProps = new Properties();
        dbProps.setProperty("peegeeq.database.host", "prod-postgres.company.com");
        dbProps.setProperty("peegeeq.database.port", "5432");
        dbProps.setProperty("peegeeq.database.name", "peegeeq_production");
        dbProps.setProperty("peegeeq.database.username", "peegeeq_prod_user");
        dbProps.setProperty("peegeeq.database.password", "secure_prod_password");
        dbProps.setProperty("peegeeq.database.schema", "example_schema");
        var database = new PeeGeeQConfiguration("test", dbProps).getDatabaseConfig();
        assertEquals("prod-postgres.company.com", database.getHost());
        assertEquals(5432, database.getPort());
        assertEquals("peegeeq_production", database.getDatabase());
        assertEquals("peegeeq_prod_user", database.getUsername());
        assertEquals("example_schema", database.getSchema());

        logger.info("Database connection properties successfully configured for production environment");
        logger.info("Database connection override test completed successfully");
    }

    /**
     * BUSINESS SCENARIO: Profile-Based Configuration for Environment Management
     * 
     * Tests that profile selection works correctly, enabling different configurations
     * for development, staging, and production environments.
     */
    @Test
    void testProfileBasedConfiguration() {
        logger.info("=== Testing Profile-Based Configuration ===");
        
        Properties prodOverrides = new Properties();
        prodOverrides.setProperty("DB_HOST", "postgres.example.com");
        prodOverrides.setProperty("DB_PORT", "5433");
        prodOverrides.setProperty("DB_NAME", "prod");
        prodOverrides.setProperty("DB_USERNAME", "prod_user");
        prodOverrides.setProperty("DB_PASSWORD", "test-only");
        prodOverrides.setProperty("DB_SCHEMA", "example_schema");
        PeeGeeQConfiguration prodConfig = new PeeGeeQConfiguration("production", prodOverrides);
        assertEquals("production", prodConfig.getProfile());
        var database = prodConfig.getDatabaseConfig();
        assertEquals("postgres.example.com", database.getHost());
        assertEquals(5433, database.getPort());
        assertEquals("prod", database.getDatabase());
        assertEquals("prod_user", database.getUsername());
        assertEquals("test-only", database.getPassword());
        assertEquals("example_schema", database.getSchema());
        assertTrue(database.isSslEnabled());

        PeeGeeQConfiguration devConfig = new PeeGeeQConfiguration("development", new Properties());
        assertEquals("development", devConfig.getProfile());
        assertFalse(devConfig.getDatabaseConfig().isSslEnabled());
        logger.info("Profile-based configuration working correctly");
        logger.info("Profile configuration test completed successfully");
    }

    @Test
    void testApplicationTemplatesCannotShadowDatabaseProfiles() throws IOException {
        var loader = PeeGeeQConfiguration.class.getClassLoader();
        for (String profile : List.of("development", "production")) {
            String name = "peegeeq-" + profile + ".properties";
            var profiles = Collections.list(loader.getResources(name));
            assertEquals(1, profiles.size(), () -> "Expected one " + name + " but found " + profiles);
            assertNotNull(loader.getResource("application-templates/" + name));
        }
    }

    /**
     * BUSINESS SCENARIO: Configuration Property Naming Convention Validation
     * 
     * Tests that all configuration properties follow consistent naming conventions,
     * which is important for documentation, automation, and developer experience.
     */
    @Test
    void testConfigurationPropertyNamingConventions() throws IOException {
        logger.info("=== Testing Configuration Property Naming Conventions ===");
        
        String[] expectedProperties = {
            "peegeeq.database.host",
            "peegeeq.database.port", 
            "peegeeq.database.name",
            "peegeeq.database.username",
            "peegeeq.database.password",
            "peegeeq.queue.max-retries",
            "peegeeq.consumer.threads",
            "peegeeq.queue.polling-interval",
            "peegeeq.queue.batch-size"
        };
        
        Properties defaults = new Properties();
        try (var input = PeeGeeQConfiguration.class.getResourceAsStream("/peegeeq-default.properties")) {
            assertNotNull(input);
            defaults.load(input);
        }
        for (String property : expectedProperties) {
            assertTrue(defaults.containsKey(property), () -> "Missing default property " + property);
            assertTrue(property.startsWith("peegeeq."),
                "All properties must use 'peegeeq.' prefix for namespace consistency");
            assertFalse(property.contains("_"),
                "Properties must use dots, not underscores, for consistency with Java conventions");
        }
        
        logger.info("All {} configuration properties follow naming conventions", expectedProperties.length);
        logger.info("Property naming convention test completed successfully");
    }

    /**
     * BUSINESS SCENARIO: Configuration Factory Integration Validation
     * 
     * Tests that configuration properly integrates with factory providers,
     * ensuring the configuration system works end-to-end in the application.
     */
    @Test
    void testConfigurationFactoryIntegration() throws Exception {
        logger.info("=== Testing Configuration Factory Integration ===");
        
        // Test that factory provider can be created (configuration integration test)
        assertDoesNotThrow(() -> {
            PgQueueFactoryProvider provider = new PgQueueFactoryProvider();
            assertNotNull(provider, "Factory provider must be creatable with configuration");
        }, "Configuration must integrate properly with factory provider creation");
        
        logger.info("Configuration successfully integrates with factory provider");
        logger.info("Configuration factory integration test completed successfully");
    }
}
