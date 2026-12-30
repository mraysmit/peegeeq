package dev.mars.peegeeq.db.config;

import dev.mars.peegeeq.db.connection.PgListenOptions;
import dev.mars.peegeeq.db.performance.SystemInfoCollector;
import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
class PoolDefaultsContractTest {
    @Test
    void standaloneConsumersUseTheDefaultProfile() {
        var config = new PeeGeeQConfiguration("default", new Properties());
        assertEquals(config.getPoolConfig(), new PgPoolConfig.Builder().build());
        assertEquals(PgListenOptions.from(config), PgListenOptions.from(null));
        var breaker = config.getCircuitBreakerConfig();
        var compatible = new PeeGeeQConfiguration.CircuitBreakerConfig(true, 7, Duration.ofSeconds(9), 12, 40);
        assertEquals(breaker.getSlowCallRateThreshold(), compatible.getSlowCallRateThreshold());
        assertEquals(breaker.getSlowCallDurationThreshold(), compatible.getSlowCallDurationThreshold());
        assertEquals(breaker.getPermittedCallsInHalfOpenState(), compatible.getPermittedCallsInHalfOpenState());
    }

    @Test
    void diagnosticsUseTheExplicitQueueLimit() {
        var overrides = new Properties();
        overrides.setProperty("peegeeq.database.pool.max-size", "7");
        overrides.setProperty("peegeeq.database.pool.max-wait-queue-size", "13");
        overrides.setProperty("peegeeq.database.pool.wait-queue-multiplier", "3");
        var config = new PeeGeeQConfiguration("default", overrides);
        assertEquals(13, config.getPoolConfig().getMaxWaitQueueSize());
        assertEquals("Optimized (7 connections, 13 wait queue)",
            SystemInfoCollector.collectSystemInfo(config).databaseConfiguration().get("Pool Configuration"));
    }

    @Test
    void profileMultiplierUsesFinalPoolSizeAndExplicitLimitTakesPrecedence() {
        var overrides = new Properties();
        overrides.setProperty("peegeeq.database.pool.max-size", "7");
        overrides.setProperty("peegeeq.database.pool.admin-max-size", "2");
        var profile = new PeeGeeQConfiguration("bitemporal-optimized", overrides);
        assertEquals(70, profile.getPoolConfig().getMaxWaitQueueSize());
        assertEquals(20, profile.getAdminPoolOptions().getMaxWaitQueueSize());
        overrides.setProperty("peegeeq.database.pool.max-wait-queue-size", "-1");
        assertEquals(-1, new PeeGeeQConfiguration("bitemporal-optimized", overrides)
            .getPoolConfig().getMaxWaitQueueSize());
    }

    @Test
    void poolOptionsApplyOverridesInMilliseconds() {
        var overrides = new Properties();
        overrides.setProperty("peegeeq.database.pool.max-size", "7");
        overrides.setProperty("peegeeq.database.pool.admin-max-size", "2");
        overrides.setProperty("peegeeq.database.pool.max-wait-queue-size", "5");
        overrides.setProperty("peegeeq.database.pool.connection-timeout-ms", "1234");
        overrides.setProperty("peegeeq.database.pool.idle-timeout-ms", "5678");
        overrides.setProperty("peegeeq.database.pool.max-lifetime-ms", "12345");
        var config = new PeeGeeQConfiguration("default", overrides);
        var options = config.getPoolConfig().toPoolOptions("test");
        assertEquals(7, options.getMaxSize());
        assertTrue(options.isShared());
        assertEquals(5, options.getMaxWaitQueueSize());
        assertEquals(1234, options.getConnectionTimeout());
        assertEquals(TimeUnit.MILLISECONDS, options.getConnectionTimeoutUnit());
        assertEquals(5678, options.getIdleTimeout());
        assertEquals(TimeUnit.MILLISECONDS, options.getIdleTimeoutUnit());
        assertEquals(12345, options.getMaxLifetime());
        assertEquals(TimeUnit.MILLISECONDS, options.getMaxLifetimeUnit());
        var admin = config.getAdminPoolOptions();
        assertEquals(2, admin.getMaxSize());
        assertFalse(admin.isShared());
        assertEquals(1234, admin.getConnectionTimeout());
        assertEquals(TimeUnit.MILLISECONDS, admin.getConnectionTimeoutUnit());
        assertThrows(NullPointerException.class, () -> config.getPoolConfig().toPoolOptions(null));
        assertThrows(IllegalArgumentException.class, () -> config.getPoolConfig().toPoolOptions(" "));
    }

    @ParameterizedTest
    @CsvSource({"database.pool.wait-queue-multiplier,-1", "database.pool.wait-queue-multiplier,2147483647",
        "database.pipelining.limit,0", "database.pool.max-size,0", "database.pool.max-wait-queue-size,-2",
        "database.pool.admin-max-size,0", "database.pool.admin-max-size,bad",
        "circuit-breaker.failure-rate-threshold,NaN", "circuit-breaker.slow-call-rate-threshold,NaN"})
    void invalidConfigurationCannotUseFallbacks(String key, String value) {
        var overrides = new Properties();
        overrides.setProperty("peegeeq." + key, value);
        assertThrows(IllegalArgumentException.class, () -> new PeeGeeQConfiguration("default", overrides));
    }
}
