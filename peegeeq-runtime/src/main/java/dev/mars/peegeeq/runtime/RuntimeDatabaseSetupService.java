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

package dev.mars.peegeeq.runtime;

import dev.mars.peegeeq.api.QueueFactoryProvider;
import dev.mars.peegeeq.api.QueueFactoryRegistrar;
import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.database.EventStoreConfig;
import dev.mars.peegeeq.api.database.QueueConfig;
import dev.mars.peegeeq.api.deadletter.DeadLetterService;
import dev.mars.peegeeq.api.health.HealthService;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.api.setup.DatabaseSetupResult;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlConnection;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Runtime database setup service that delegates to an injected DatabaseSetupService.
 *
 * This service acts as a facade that:
 * 1. Delegates all DatabaseSetupService operations to the injected implementation
 * 2. Provides access to services (subscription, dead letter, health) via the ServiceProvider interface
 * 3. Manages factory registration callbacks for queue implementations
 *
 * This class is part of peegeeq-runtime and provides the composition layer
 * for wiring together all implementation modules.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-06
 * @version 1.0
 */
public class RuntimeDatabaseSetupService implements DatabaseSetupService {

    private static final Logger logger = LoggerFactory.getLogger(RuntimeDatabaseSetupService.class);

    private final DatabaseSetupService delegate;
    private final List<Consumer<QueueFactoryRegistrar>> factoryRegistrations = new ArrayList<>();

    /**
     * Creates runtime database setup service with an injected delegate.
     *
     * @param delegate The DatabaseSetupService implementation to delegate to
     */
    public RuntimeDatabaseSetupService(DatabaseSetupService delegate) {
        this.delegate = Objects.requireNonNull(delegate, "DatabaseSetupService delegate cannot be null");
        logger.info("RuntimeDatabaseSetupService initialized with delegate: {}", 
                delegate.getClass().getSimpleName());
    }

    /**
     * Adds a factory registration callback that will be invoked during setup.
     *
     * @param registration A consumer that registers a factory with the registrar
     */
    @Override
    public void addFactoryRegistration(Consumer<QueueFactoryRegistrar> registration) {
        Objects.requireNonNull(registration, "Factory registration cannot be null");
        factoryRegistrations.add(registration);
        delegate.addFactoryRegistration(registration);
        logger.debug("Added factory registration, passed to delegate");
    }

    /**
     * Gets the factory registrations for use by the delegate during setup.
     *
     * @return List of factory registration callbacks
     */
    public List<Consumer<QueueFactoryRegistrar>> getFactoryRegistrations() {
        return List.copyOf(factoryRegistrations);
    }

    // ========== DatabaseSetupService delegation ==========

    @Override
    public Future<DatabaseSetupResult> createCompleteSetup(DatabaseSetupRequest request) {
        return delegate.createCompleteSetup(request);
    }

    @Override
    public Future<DatabaseSetupResult> connectToExistingSetup(DatabaseSetupRequest request) {
        return delegate.connectToExistingSetup(request);
    }

    @Override
    public Future<Void> destroySetup(String setupId) {
        return delegate.destroySetup(setupId);
    }

    @Override
    public Future<Void> detachSetup(String setupId) {
        return delegate.detachSetup(setupId);
    }

    @Override
    public Future<Void> dropSetupDatabase(String setupId, String confirmDatabaseName) {
        return delegate.dropSetupDatabase(setupId, confirmDatabaseName);
    }

    @Override
    public Future<DatabaseSetupStatus> getSetupStatus(String setupId) {
        return delegate.getSetupStatus(setupId);
    }

    @Override
    public Future<DatabaseSetupResult> getSetupResult(String setupId) {
        return delegate.getSetupResult(setupId);
    }

    @Override
    public Future<Void> addQueue(String setupId, QueueConfig queueConfig) {
        return delegate.addQueue(setupId, queueConfig);
    }

    @Override
    public Future<Void> removeQueue(String setupId, String queueName) {
        return delegate.removeQueue(setupId, queueName);
    }

    @Override
    public Future<dev.mars.peegeeq.api.setup.SetupReloadReport> reloadPersistedSetups() {
        return delegate.reloadPersistedSetups();
    }

    @Override
    public Future<Void> addEventStore(String setupId, EventStoreConfig eventStoreConfig) {
        return delegate.addEventStore(setupId, eventStoreConfig);
    }

    @Override
    public Future<Void> removeEventStore(String setupId, String storeName) {
        return delegate.removeEventStore(setupId, storeName);
    }

    @Override
    public Future<Set<String>> getAllActiveSetupIds() {
        return delegate.getAllActiveSetupIds();
    }

    // ========== ServiceProvider delegation ==========

    @Override
    public SubscriptionService getSubscriptionServiceForSetup(String setupId) {
        return delegate.getSubscriptionServiceForSetup(setupId);
    }

    @Override
    public DeadLetterService getDeadLetterServiceForSetup(String setupId) {
        return delegate.getDeadLetterServiceForSetup(setupId);
    }

    @Override
    public HealthService getHealthServiceForSetup(String setupId) {
        return delegate.getHealthServiceForSetup(setupId);
    }

    @Override
    public QueueFactoryProvider getQueueFactoryProviderForSetup(String setupId) {
        return delegate.getQueueFactoryProviderForSetup(setupId);
    }

    @Override
    public dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot getSaturationSnapshotForSetup(String setupId) {
        return delegate.getSaturationSnapshotForSetup(setupId);
    }

    @Override
    public <T> Future<T> withAdminConnection(String setupId,
            BiFunction<DatabaseConfig, SqlConnection, Future<T>> work) {
        return delegate.withAdminConnection(setupId, work);
    }

    @Override
    public Future<DatabaseConfig> getDatabaseConfig(String setupId) {
        return delegate.getDatabaseConfig(setupId);
    }

    @Override
    public Future<Void> close() {
        return delegate.close();
    }
}

