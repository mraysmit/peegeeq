package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.api.EventStore;
import dev.mars.peegeeq.api.EventStoreFactory;
import dev.mars.peegeeq.api.credentials.CredentialProvider;
import dev.mars.peegeeq.api.credentials.SuppliedCredentialProvider;
import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.database.EventStoreConfig;
import dev.mars.peegeeq.api.database.QueueConfig;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.setup.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Context;
import io.vertx.core.json.JsonObject;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import dev.mars.peegeeq.api.QueueFactoryRegistrar;
import dev.mars.peegeeq.api.info.PeeGeeQInfoCodes;

public class PeeGeeQDatabaseSetupService implements DatabaseSetupService {

    private static final Logger logger = LoggerFactory.getLogger(PeeGeeQDatabaseSetupService.class);

    private final Optional<Function<PeeGeeQManager, EventStoreFactory>> eventStoreFactoryProvider;

    // Factory registrations to apply during setup
    private final List<Consumer<QueueFactoryRegistrar>> factoryRegistrations = new ArrayList<>();

    private record QueueKey(String setupId, String queueName) {}
    private final Set<QueueKey> changingQueues = ConcurrentHashMap.newKeySet();
    private final Map<String, DatabaseSetupResult> activeSetups = new ConcurrentHashMap<>();
    private final Map<String, DatabaseConfig> setupDatabaseConfigs = new ConcurrentHashMap<>();
    private final Map<String, PeeGeeQManager> activeManagers = new ConcurrentHashMap<>();
    private final Map<String, Map<String, EventStoreConfig>> eventStoreConfigs = new ConcurrentHashMap<>();

    // Reuse Vert.x instance when running inside Vert.x; otherwise create a new one
    // lazily
    private final Vertx vertx;
    private final boolean ownsVertx;

    // Dedicated worker executor to ensure setup runs off the event-loop (no Vert.x context issues)
    private final WorkerExecutor setupWorkerExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Promise<Void> closePromise;
    private final Future<Void> closeFuture;

    private final DatabaseTemplateManager templateManager;
    private final PgAdminPool admin;
    private final SqlTemplateProcessor templateProcessor = new SqlTemplateProcessor();

    // Durable binding registry (Phase R) — null when no registry database is configured, in which
    // case persistBinding requests and reloadPersistedSetups fail loudly instead of no-op'ing.
    private final SetupBindingRegistry bindingRegistry;
    private final CredentialProvider credentialProvider;
    private Future<Void> registryReadyFuture;

    // Serialises object config (QueueConfig / EventStoreConfig) into the self-describing object registry.
    // JavaTimeModule so Duration fields (e.g. QueueConfig.visibilityTimeout) round-trip cleanly.
    private final ObjectMapper registryMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    /**
     * Registers pre-built setup state for a given setupId.
     * Package-private intended only for lifecycle tests that need to
     * verify teardown ordering without running the full setup flow.
     */
    void registerSetupForTesting(String setupId, DatabaseSetupResult result,
                                 DatabaseConfig config, PeeGeeQManager manager) {
        activeSetups.put(setupId, result);
        setupDatabaseConfigs.put(setupId, config);
        activeManagers.put(setupId, manager);
    }

    /**
     * Creates a new database setup service without EventStore support.
     * Use this constructor when EventStore functionality is not needed.
     */
    public PeeGeeQDatabaseSetupService() {
        this((Function<PeeGeeQManager, EventStoreFactory>) null);
    }

    /**
     * Creates a new database setup service with optional EventStore support.
     * The factory provider function allows late binding of the EventStoreFactory,
     * which is necessary because the factory typically depends on the
     * PeeGeeQManager
     * that is created during setup.
     * 
     * @param eventStoreFactoryProvider Function that creates an EventStoreFactory
     *                                  given a PeeGeeQManager,
     *                                  or null if EventStore support is not needed
     */
    public PeeGeeQDatabaseSetupService(Function<PeeGeeQManager, EventStoreFactory> eventStoreFactoryProvider) {
        this(eventStoreFactoryProvider, null, null);
    }

    /**
     * Creates a setup service with an optional durable binding registry (Phase R).
     *
     * @param eventStoreFactoryProvider optional EventStore factory provider (see the 1-arg constructor)
     * @param registryDatabase          coordinates of the bootstrap registry database holding
     *                                  {@code peegeeq_setup_bindings}, or null to run without a
     *                                  registry (persistBinding requests then fail loudly)
     * @param credentialProvider        resolves persisted {@code credential_ref}s at reload time;
     *                                  null selects the supplied-at-connect core default, which
     *                                  cannot resolve references
     */
    public PeeGeeQDatabaseSetupService(Function<PeeGeeQManager, EventStoreFactory> eventStoreFactoryProvider,
                                       DatabaseConfig registryDatabase,
                                       CredentialProvider credentialProvider) {
        this(eventStoreFactoryProvider, registryDatabase, credentialProvider, PeeGeeQConfiguration.defaults());
    }

    public PeeGeeQDatabaseSetupService(Function<PeeGeeQManager, EventStoreFactory> eventStoreFactoryProvider,
                                       DatabaseConfig registryDatabase, CredentialProvider credentialProvider,
                                       PeeGeeQConfiguration adminConfiguration) {
        java.util.Objects.requireNonNull(adminConfiguration, "adminConfiguration");
        this.eventStoreFactoryProvider = Optional.ofNullable(eventStoreFactoryProvider);
        // Capture the construction context, not the setup worker that may later call close().
        // For an owned Vert.x the service is constructed off-context, so this is deliberately
        // context-free and remains observable after the setup worker executor is terminated.
        this.closePromise = Promise.promise();
        this.closeFuture = closePromise.future();

        // If we're inside a Vert.x context, reuse the owning Vertx instance; otherwise
        // create a new one
        var ctx = Vertx.currentContext();
        this.ownsVertx = (ctx == null);
        this.vertx = (ctx != null) ? ctx.owner() : Vertx.vertx();
        this.setupWorkerExecutor = this.vertx.createSharedWorkerExecutor("peegeeq-setup-worker", 20);
        this.admin = new PgAdminPool(vertx, adminConfiguration);
        this.templateManager = new DatabaseTemplateManager(vertx, admin);
        this.bindingRegistry = (registryDatabase != null)
                ? new SetupBindingRegistry(admin, registryDatabase) : null;
        this.credentialProvider = (credentialProvider != null)
                ? credentialProvider : new SuppliedCredentialProvider();

        if (this.eventStoreFactoryProvider.isPresent()) {
            logger.info("Database setup service initialized with EventStore factory provider");
        } else {
            logger.info("Database setup service initialized without EventStore support");
        }
        if (this.bindingRegistry != null) {
            logger.info("Durable setup-binding registry configured (schema '{}', database '{}')",
                    registryDatabase.getSchema(), registryDatabase.getDatabaseName());
        }
    }

    /**
     * Adds a factory registration callback that will be invoked during setup.
     * This allows implementation modules to register their factories without
     * creating direct dependencies.
     *
     * @param registration A consumer that registers a factory with the registrar
     */
    @Override
    public void addFactoryRegistration(Consumer<QueueFactoryRegistrar> registration) {
        factoryRegistrations.add(registration);
        logger.debug("Added factory registration callback, total registrations: {}", factoryRegistrations.size());
    }

    WorkerExecutor setupWorkerExecutor() {
        return setupWorkerExecutor;
    }

    @Override
    public Future<DatabaseSetupResult> createCompleteSetup(DatabaseSetupRequest request) {
        // Capture context for tracing restoration in later steps
        Context currentCtx = Vertx.currentContext();
        final TraceCtx capturedTrace = (currentCtx != null) ? (TraceCtx) currentCtx.get(TraceContextUtil.CONTEXT_TRACE_KEY) : null;

        // Validate schema parameter BEFORE creating database
        String schema = request.getDatabaseConfig().getSchema();
        if (schema == null || schema.isBlank()) {
            logger.error("Schema parameter is required and cannot be null or blank");
            return Future.failedFuture(
                new IllegalArgumentException("Schema parameter is required and cannot be null or blank"));
        }

        // Validate schema name using PostgreSqlIdentifierValidator
        try {
            dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator.validate(schema, "Schema");
            logger.info("Schema validation passed: {}", schema);
        } catch (IllegalArgumentException e) {
            logger.error("Schema validation failed: {}", e.getMessage());
            return Future.failedFuture(e);
        }

        final PeeGeeQConfiguration config;
        try {
            config = createConfiguration(request, request.getSetupId());
            request.getQueues().forEach(config::forQueue);
        } catch (RuntimeException failure) {
            logger.warn("Invalid setup configuration for {}", request.getSetupId(), failure);
            return Future.failedFuture(new IllegalArgumentException("Invalid setup configuration", failure));
        }

        // Offload the entire setup sequence involving blocking DB creation to a worker thread
        // using our tracing wrapper to ensure context propagation
        // 1. Create database from template reactively
        return createDatabaseFromTemplate(request.getDatabaseConfig())
                .map(v -> request)
                .onFailure(ex ->
                    logger.error("STEP 1 FAILED for setupId={}: {}", request.getSetupId(), ex.getMessage(), ex))
                .transform(ar -> {
                    if (ar.failed()) {
                        return Future.failedFuture(new RuntimeException("Database creation failed", ar.cause()));
                    }
                    return Future.succeededFuture(ar.result());
                })
                .compose(req -> {
                    // 2. Apply schema migrations asynchronously
                    return applySchemaTemplates(req);
                })
                .compose(req -> {
                    // 3. Create PeeGeeQ configuration and manager (use setupId as profile)
                    // A PeeGeeQ setup is an independent instance — its own database, schema, manager and
                    // LISTEN/NOTIFY connections — so it owns its OWN Vert.x. That per-setup Vert.x IS the
                    // isolation boundary, by design; do NOT share one Vert.x across setups. Thread/resource
                    // cost is a SEPARATE concern and must not be bought by collapsing this isolation (use a
                    // shared bounded worker pool or virtual threads instead). Phase F1 did exactly that —
                    // shared the service Vert.x to drop the per-setup Vert.x and the "already on a Vert.x
                    // context" warning — and it broke native LISTEN/NOTIFY for the SECOND setup: on a shared
                    // Vert.x a second setup's dedicated LISTEN connection silently receives no notifications,
                    // so its live SSE tail never delivers. (The required isolation is at the
                    // Vert.x/event-loop-transport level; a fresh context on a shared Vert.x does NOT fix it.)
                    // Reverted 2026-06-27; full analysis in
                    // docs-design/tasks/SCHEMA-PROCESSING-GAPS-CRITICAL-17-Jun-2026.md (Phase F1). The fresh
                    // SimpleMeterRegistry mirrors the prior config-only constructor.
                    PeeGeeQManager manager = new PeeGeeQManager(config, new SimpleMeterRegistry());
                    return manager.start().map(v -> {
                        // Store manager for later steps
                        activeManagers.put(req.getSetupId(), manager);
                        return new Object[] { req, manager };
                    });
                })
                .compose(arr -> {
                    DatabaseSetupRequest req = (DatabaseSetupRequest) arr[0];
                    // Validate that all required tables exist in the schema
                    return validateDatabaseInfrastructure(req.getDatabaseConfig(), capturedTrace)
                            .map(v -> arr);
                })
                .compose(arr -> {
                    DatabaseSetupRequest req = (DatabaseSetupRequest) arr[0];
                    DatabaseSetupResult result;
                    // Resolved implementation kinds captured during factory creation, recorded in the
                    // self-describing object registry below (queues only — event store rows are written at
                    // schema-apply time where their 'bitemporal' kind is already known).
                    Map<String, String> resolvedKinds = new HashMap<>();
                    Map<String, QueueConfig> queueConfigs = new HashMap<>();

                    // Restore MDC for this block so factory creation logs have traceId
                    try (var ignored = (capturedTrace != null) ? TraceContextUtil.mdcScope(capturedTrace) : null) {
                        logger.info("STEP 4: Create queues and event stores");
                        PeeGeeQManager manager = (PeeGeeQManager) arr[1];

                        // Register queue factory implementations with the manager's provider
                        registerAvailableQueueFactories(manager);

                        // Create event store factory from provider if available
                        Optional<EventStoreFactory> eventStoreFactory = eventStoreFactoryProvider
                                .map(provider -> provider.apply(manager));
                        if (eventStoreFactory.isPresent()) {
                            registerEventStoreFactory(manager, eventStoreFactory.get());
                        }

                        // 4. Create queues and event stores
                        Map<String, QueueFactory> queueFactories = createQueueFactories(manager, req.getQueues(),
                                queueConfigs, resolvedKinds);
                        Map<String, EventStore<?>> eventStores = createEventStores(manager, req.getEventStores(),
                                eventStoreFactory);

                        result = new DatabaseSetupResult(
                                req.getSetupId(), queueFactories, eventStores, DatabaseSetupStatus.ACTIVE);
                        queueConfigs.forEach(result::putQueueConfig);

                        activeSetups.put(req.getSetupId(), result);
                        setupDatabaseConfigs.put(req.getSetupId(), req.getDatabaseConfig());
                        logger.info("Stored DB config for setup: {} host={} db={}",
                                req.getSetupId(),
                                req.getDatabaseConfig() != null ? req.getDatabaseConfig().getHost() : "NULL",
                                req.getDatabaseConfig() != null ? req.getDatabaseConfig().getDatabaseName() : "NULL");
                        // activeManagers.put(req.getSetupId(), manager); // Already added in Step 3
                    }

                    // Record resolved queue kinds in the object registry, persist the durable
                    // binding when the caller opted in, then return the setup result.
                    final DatabaseSetupResult finalResult = result;
                    return persistQueueRegistry(req.getDatabaseConfig(), queueConfigs, resolvedKinds)
                            .compose(v -> maybePersistBinding(req, finalResult.getSetupId()))
                            .map(finalResult);
                })
                .transform(ar -> {
                    if (ar.succeeded()) {
                        return Future.succeededFuture(ar.result());
                    }
                    Throwable ex = ar.cause();
                    if (isDatabaseCreationConflict(ex)) {
                        logger.debug(
                                "Database creation conflict for setup: {} — concurrent request already created it",
                                request.getSetupId());
                        return Future.failedFuture(new DatabaseCreationConflictException(
                                "Database creation conflict: " + request.getSetupId()));
                    }

                    logger.error("Failed to create database setup: {} - {}", request.getSetupId(), ex.getMessage());

                    // Clean up any partially created resources asynchronously
                    return destroySetup(request.getSetupId())
                            .onFailure(cleanupEx ->
                                logger.error("Failed to clean up after setup failure: {}", request.getSetupId(),
                                        cleanupEx))
                            .transform(ar2 -> Future.failedFuture(
                                    new RuntimeException(
                                            "Failed to create database setup: " + request.getSetupId(), ex)));
                });
    }

    @Override
    public Future<DatabaseSetupResult> connectToExistingSetup(DatabaseSetupRequest request) {
        Context currentCtx = Vertx.currentContext();
        final TraceCtx capturedTrace = (currentCtx != null)
                ? (TraceCtx) currentCtx.get(TraceContextUtil.CONTEXT_TRACE_KEY) : null;

        // Validate the schema identifier (same guard as create) — but connect must NEVER create anything.
        String schema = request.getDatabaseConfig().getSchema();
        if (schema == null || schema.isBlank()) {
            logger.error("Schema parameter is required and cannot be null or blank");
            return Future.failedFuture(
                    new IllegalArgumentException("Schema parameter is required and cannot be null or blank"));
        }
        try {
            dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator.validate(schema, "Schema");
        } catch (IllegalArgumentException e) {
            logger.error("Schema validation failed: {}", e.getMessage());
            return Future.failedFuture(e);
        }

        try {
            validateOptions(request);
        } catch (IllegalArgumentException failure) {
            logger.warn("Invalid connect options for {}", request.getSetupId(), failure);
            return Future.failedFuture(failure);
        }
        final DatabaseConfig dbConfig = request.getDatabaseConfig();
        logger.info("CONNECT: attaching to existing setup (expected id '{}') in schema '{}' of database '{}'",
                request.getSetupId(), schema, dbConfig.getDatabaseName());

        // The id resources are actually attached under is the id RECOVERED from the schema, not the
        // request's (which may be blank on the estate auto-reload path). Capture it once the manager is
        // stored so the failure path cleans up the right entry — and skip cleanup entirely when nothing
        // was attached (avoids destroySetup(null), which NPEs, and never tears down an unrelated setup).
        final AtomicReference<String> attachedId = new AtomicReference<>();

        // 1. Validate the PeeGeeQ schema already exists (fails clearly if tables are missing). Never creates.
        return validateDatabaseInfrastructure(dbConfig, capturedTrace)
                // 2. Reconstitute identity + object inventory from the self-describing registry tables.
                .compose(v -> reconstituteFromRegistry(dbConfig, request.getSetupId()))
                // 3. Start the manager (own Vert.x + pool). PeeGeeQManager.start() is non-destructive.
                .compose(contents -> {
                    // Refuse a duplicate attach: the recovered id is the authoritative identity. If it is
                    // already active in this service, fail WITHOUT touching the existing manager (nothing has
                    // been attached for this call yet, so attachedId stays null and cleanup is skipped) —
                    // overwriting the map entry would silently leak the first manager's Vert.x + pool.
                    if (activeManagers.containsKey(contents.setupId)) {
                        return Future.<Object[]>failedFuture(new IllegalStateException(
                                "Setup '" + contents.setupId + "' is already active; refusing duplicate connect"));
                    }
                    PeeGeeQConfiguration config = createConfiguration(request, contents.setupId);
                    PeeGeeQManager manager = new PeeGeeQManager(config, new SimpleMeterRegistry());
                    return manager.start().map(v -> {
                        activeManagers.put(contents.setupId, manager);
                        attachedId.set(contents.setupId);
                        return new Object[] { manager, contents };
                    });
                })
                // 4. Register the RECONSTITUTED factories and repopulate the in-memory maps. No registry writes.
                .map(arr -> {
                    PeeGeeQManager manager = (PeeGeeQManager) arr[0];
                    ReconstitutedContents contents = (ReconstitutedContents) arr[1];
                    try (var ignored = (capturedTrace != null) ? TraceContextUtil.mdcScope(capturedTrace) : null) {
                        logger.info("CONNECT: reconstituting {} queue(s) and {} event store(s) for setup '{}'",
                                contents.queues.size(), contents.eventStores.size(), contents.setupId);

                        registerAvailableQueueFactories(manager);
                        Optional<EventStoreFactory> eventStoreFactory = eventStoreFactoryProvider
                                .map(provider -> provider.apply(manager));
                        if (eventStoreFactory.isPresent()) {
                            registerEventStoreFactory(manager, eventStoreFactory.get());
                        }

                        Map<String, QueueConfig> queueConfigs = new HashMap<>();
                        Map<String, QueueFactory> queueFactories =
                                createQueueFactories(manager, contents.queues, queueConfigs);
                        Map<String, EventStore<?>> eventStores =
                                createEventStores(manager, contents.eventStores, eventStoreFactory);

                        DatabaseSetupResult result = new DatabaseSetupResult(
                                contents.setupId, queueFactories, eventStores, DatabaseSetupStatus.ACTIVE);
                        queueConfigs.forEach(result::putQueueConfig);

                        // Repopulate event-store configs so removeEventStore works after a connect/reload.
                        if (!contents.eventStoreConfigs.isEmpty()) {
                            eventStoreConfigs.computeIfAbsent(contents.setupId, k -> new ConcurrentHashMap<>())
                                    .putAll(contents.eventStoreConfigs);
                        }

                        activeSetups.put(contents.setupId, result);
                        setupDatabaseConfigs.put(contents.setupId, dbConfig);
                        logger.info("CONNECT complete: setup '{}' attached and ACTIVE (schema '{}')",
                                contents.setupId, schema);
                        return result;
                    }
                })
                // Persist the binding for the RECOVERED id when the caller opted in. A persist
                // failure fails the connect; the transform below then detaches the setup, so the
                // outcome is atomic — attached-and-remembered, or neither.
                .compose(result -> maybePersistBinding(request, result.getSetupId()).map(result))
                .transform(ar -> {
                    if (ar.succeeded()) {
                        return Future.succeededFuture(ar.result());
                    }
                    Throwable ex = ar.cause();
                    logger.error("Failed to connect to existing setup '{}': {}", request.getSetupId(),
                            ex.getMessage(), ex);
                    String cleanupId = attachedId.get();
                    if (cleanupId == null) {
                        // Failed at validate/reconstitute, or the duplicate-attach guard — nothing was
                        // attached for this call, so there is no manager/pool to release. Do NOT call
                        // destroySetup(null) (NPEs) or on the request id (may not match the recovered id).
                        return Future.failedFuture(new RuntimeException(
                                "Failed to connect to existing setup: " + request.getSetupId(), ex));
                    }
                    // Detach the partially-attached resources under the id they were actually stored under,
                    // WITHOUT dropping data (destroySetup is non-destructive — it closes the manager and
                    // clears in-memory maps only).
                    return destroySetup(cleanupId)
                            .onFailure(cleanupEx -> logger.error(
                                    "Failed to clean up after connect failure: {}", cleanupId, cleanupEx))
                            .transform(ar2 -> Future.failedFuture(new RuntimeException(
                                    "Failed to connect to existing setup: " + cleanupId, ex)));
                });
    }

    /**
     * Reconstitutes a setup's identity and object inventory from its own self-describing registry tables
     * ({@code peegeeq_setup_metadata} + {@code peegeeq_object_registry}) — never inferring from table
     * shapes. Read-only. Fails clearly if the metadata row is absent (not a self-describing PeeGeeQ setup,
     * or provisioned before the registry tables existed) or if the recovered id contradicts the expected id.
     */
    private Future<ReconstitutedContents> reconstituteFromRegistry(DatabaseConfig dbConfig, String expectedSetupId) {
        String schema = dbConfig.getSchema();
        return admin.withConnection(dbConfig, conn ->
                conn.preparedQuery("SELECT setup_id FROM " + schema + ".peegeeq_setup_metadata LIMIT 1").execute()
                        .compose(metaRows -> {
                            var it = metaRows.iterator();
                            if (!it.hasNext()) {
                                return Future.<ReconstitutedContents>failedFuture(new IllegalStateException(
                                        "No peegeeq_setup_metadata row in schema '" + schema
                                                + "' — not a self-describing PeeGeeQ setup (or provisioned before the registry existed)"));
                            }
                            String recoveredSetupId = it.next().getString("setup_id");
                            if (expectedSetupId != null && !expectedSetupId.isBlank()
                                    && !expectedSetupId.equals(recoveredSetupId)) {
                                return Future.<ReconstitutedContents>failedFuture(new IllegalStateException(
                                        "Setup id mismatch: schema '" + schema + "' self-identifies as '"
                                                + recoveredSetupId + "' but connect requested '" + expectedSetupId + "'"));
                            }
                            return conn.preparedQuery("SELECT object_name, kind, config::text AS config FROM "
                                            + schema + ".peegeeq_object_registry "
                                            + "WHERE config <> jsonb_build_object('deleted', true) ORDER BY object_name").execute()
                                    .compose(objRows -> buildReconstitutedContents(recoveredSetupId, objRows));
                        })
        );
    }

    /**
     * Turns object-registry rows into typed {@link QueueConfig} / {@link EventStoreConfig} lists. A queue's
     * reconstituted {@code implementationType} is forced to the recorded {@code kind} so the factory is
     * rebuilt as the exact type actually used, not re-resolved to the best-available type.
     */
    private Future<ReconstitutedContents> buildReconstitutedContents(String setupId, RowSet<Row> objRows) {
        List<QueueConfig> queues = new ArrayList<>();
        List<EventStoreConfig> eventStores = new ArrayList<>();
        Map<String, EventStoreConfig> eventStoreConfigsByName = new HashMap<>();
        for (Row row : objRows) {
            String objectName = row.getString("object_name");
            String kind = row.getString("kind");
            String configJson = row.getString("config");
            try {
                if ("bitemporal".equals(kind)) {
                    EventStoreConfig esc = registryMapper.readValue(configJson, EventStoreConfig.class);
                    eventStores.add(esc);
                    eventStoreConfigsByName.put(esc.getEventStoreName(), esc);
                } else {
                    QueueConfig fromJson = registryMapper.readValue(configJson, QueueConfig.class);
                    QueueConfig withKind = new QueueConfig.Builder()
                            .queueName(fromJson.getQueueName())
                            .visibilityTimeout(fromJson.getVisibilityTimeout())
                            .maxRetries(fromJson.getMaxRetries())
                            .deadLetterEnabled(fromJson.isDeadLetterEnabled())
                            .batchSize(fromJson.getBatchSize())
                            .pollingInterval(fromJson.getPollingInterval())
                            .fifoEnabled(fromJson.isFifoEnabled())
                            .deadLetterQueueName(fromJson.getDeadLetterQueueName())
                            .implementationType(kind)
                            .build();
                    queues.add(withKind);
                }
            } catch (Exception e) {
                return Future.failedFuture(new RuntimeException(
                        "Failed to deserialise object registry config for '" + objectName + "' (kind=" + kind + ")", e));
            }
        }
        return Future.succeededFuture(
                new ReconstitutedContents(setupId, queues, eventStores, eventStoreConfigsByName));
    }

    /** Setup identity + object inventory recovered from the self-describing registry tables on connect. */
    private static final class ReconstitutedContents {
        final String setupId;
        final List<QueueConfig> queues;
        final List<EventStoreConfig> eventStores;
        final Map<String, EventStoreConfig> eventStoreConfigs;

        ReconstitutedContents(String setupId, List<QueueConfig> queues, List<EventStoreConfig> eventStores,
                              Map<String, EventStoreConfig> eventStoreConfigs) {
            this.setupId = setupId;
            this.queues = queues;
            this.eventStores = eventStores;
            this.eventStoreConfigs = eventStoreConfigs;
        }
    }

    private Future<Void> createDatabaseFromTemplate(DatabaseConfig dbConfig) {
        logger.debug("Creating database with admin connection: host={}, port={}, username={}",
                dbConfig.getHost(), dbConfig.getPort(), dbConfig.getUsername());

        return templateManager.createDatabaseFromTemplate(
                dbConfig.getHost(),
                dbConfig.getPort(),
                dbConfig.getUsername(),
                dbConfig.getPassword(),
                dbConfig.getDatabaseName(),
                dbConfig.getTemplateDatabase() != null ? dbConfig.getTemplateDatabase() : "template0",
                dbConfig.getEncoding(),
                Map.of(), dbConfig.isSslEnabled());
    }

    /**
     * Apply schema templates asynchronously without blocking.
     * Returns Future for proper async chaining.
     *
     * NOTE: Schema validation is performed in createCompleteSetup() before this method is called.
     */
    private Future<DatabaseSetupRequest> applySchemaTemplates(DatabaseSetupRequest request) {

        // withTransaction so the whole schema provisioning — base DDL, per-queue/event-store tables, the
        // self-identifying metadata row, and the event-store registry rows — commits or rolls back as one.
        // A create that fails mid-apply then leaves no partial schema/registry for a later connect to treat
        // as truth. All templates are plain DDL / DO blocks (no CONCURRENTLY, CREATE DATABASE, or explicit
        // BEGIN/COMMIT), so they are safe to run inside a single explicit transaction.
        return admin.withTransaction(request.getDatabaseConfig(), connection -> {
            // Apply base template; on permission errors, fall back to minimal core schema
            // (no extensions)
            // NOTE: PostgreSQL will emit NOTICE messages for "DROP TABLE IF NOT EXISTS"
            // when tables don't exist.
            // These appear as WARN in Vert.x logs but are expected and harmless during
            // fresh database setup.
            logger.info(
                    "[{}] Applying base template (PostgreSQL NOTICE messages about non-existent tables are expected during fresh setup)",
                    PeeGeeQInfoCodes.SCHEMA_SETUP_STARTED);

            // Build the complete Future chain that MUST complete before connection is
            // released
            Map<String, String> baseParams = Map.of("schema", request.getDatabaseConfig().getSchema());
            return templateProcessor.applyTemplate(connection, "base", baseParams)
                    .onSuccess(v -> logger.debug("Base template SQL executed"))
                    .compose(v -> {
                        // CRITICAL: Verify that the templates were actually created
                        // CREATE EXTENSION IF NOT EXISTS will "succeed" even when lacking permissions,
                        // but the template tables won't be created without the extensions
                        logger.debug("Verifying templates exist in " + request.getDatabaseConfig().getSchema()
                                + " schema...");
                        return verifyTemplatesExist(connection, request.getDatabaseConfig().getSchema());
                    })
                    .onSuccess(v -> logger.info("[{}] Base template verified - all required templates exist",
                            PeeGeeQInfoCodes.INFRASTRUCTURE_READY))
                    // Record the self-identifying setup metadata row once the registry tables exist, so the
                    // schema itself declares "this schema IS setup X" for connectToExistingSetup to recognise.
                    .compose(v -> insertSetupMetadata(connection, request))
                    .map(Boolean.TRUE)
                    .compose(baseApplied -> {
                        // Only create per-queue tables if base template (with templates) was applied
                        if (Boolean.TRUE.equals(baseApplied)) {
                            Future<Void> queueChain = Future.succeededFuture();
                            for (QueueConfig queueConfig : request.getQueues()) {
                                queueChain = queueChain.compose(v2 -> {
                                    logger.info("[{}] Creating queue table: {}", PeeGeeQInfoCodes.TABLE_CREATED,
                                            queueConfig.getQueueName());
                                    Map<String, String> params = Map.of(
                                            "queueName", queueConfig.getQueueName(),
                                            "schema", request.getDatabaseConfig().getSchema());
                                    return templateProcessor.applyTemplate(connection, "queue", params)
                                            .onSuccess(v3 -> logger.info("[{}] Queue table created: {}",
                                                    PeeGeeQInfoCodes.QUEUE_CREATED, queueConfig.getQueueName()));
                                });
                            }
                            return queueChain.map(baseApplied);
                        } else {
                            // CRITICAL: If queues were requested but template failed, this is an error!
                            if (!request.getQueues().isEmpty()) {
                                String errorMsg = String.format(
                                        "Cannot create queues [%s] because database template creation failed due to insufficient permissions. "
                                                +
                                                "Queue tables require peegeeq.queue_template which could not be created. "
                                                +
                                                "Grant CREATE EXTENSION permission to the database user or use outbox pattern instead.",
                                        request.getQueues().stream()
                                                .map(QueueConfig::getQueueName)
                                                .collect(Collectors.joining(", ")));
                                logger.error(errorMsg);
                                return Future.failedFuture(new IllegalStateException(errorMsg));
                            }
                            logger.info("No queues requested, minimal core schema is sufficient");
                            return Future.succeededFuture(baseApplied);
                        }
                    })
                    .compose(baseApplied -> {
                        // Core operational tables (queue_messages, outbox, dead_letter_queue) are now
                        // created by the base template (04a-04c), so no separate step needed
                        logger.debug("Core operational tables created by base template");
                        return Future.succeededFuture(baseApplied);
                    })
                    .compose(baseApplied -> {
                        // Only create event store tables if base template was applied
                        logger.debug("EVENT STORE COMPOSE: baseApplied={}, eventStoreCount={}", baseApplied,
                                request.getEventStores().size());
                        if (Boolean.TRUE.equals(baseApplied)) {
                            logger.debug("BASE APPLIED TRUE - creating {} event stores",
                                    request.getEventStores().size());
                            // Create all event store tables in parallel
                            List<Future<Void>> eventStoreFutures = new ArrayList<>();
                            for (EventStoreConfig config : request.getEventStores()) {
                                logger.debug("Adding event store {} to futures list", config.getTableName());
                                logger.info("[{}] Creating event store table: {} in schema: {}",
                                        PeeGeeQInfoCodes.TABLE_CREATED, config.getTableName(),
                                        request.getDatabaseConfig().getSchema());
                                Map<String, String> params = Map.of(
                                        "tableName", config.getTableName(),
                                        "schema", request.getDatabaseConfig().getSchema(),
                                        "notificationPrefix", config.getNotificationPrefix());
                                Future<Void> future = templateProcessor
                                        .applyTemplate(connection, "eventstore", params)
                                        .compose(v3 -> config.isAggregateSummaryEnabled()
                                                ? templateProcessor.applyTemplate(connection, "eventstore-aggregate-summary", params)
                                                : Future.succeededFuture())
                                        // Register the event store in the self-describing object registry. Its kind is
                                        // unambiguously 'bitemporal'; the full config is stored so connect can rebuild it.
                                        .compose(v3 -> insertObjectRegistry(connection,
                                                request.getDatabaseConfig().getSchema(),
                                                config.getTableName(), "bitemporal", config))
                                        .onSuccess(v3 -> logger.info("[{}] Event store table created: {}",
                                                PeeGeeQInfoCodes.EVENT_STORE_CREATED, config.getTableName()))
                                        .onFailure(err -> logger.error("Failed to create event store table {}: {}",
                                                config.getTableName(), err.getMessage(), err));
                                eventStoreFutures.add(future);
                            }
                            // Wait for ALL event stores to be created
                            logger.debug("Waiting for {} event store futures", eventStoreFutures.size());
                            return Future.all(eventStoreFutures)
                                    .onSuccess(v -> logger.info("[{}] All event stores created successfully",
                                            PeeGeeQInfoCodes.INFRASTRUCTURE_READY))
                                    .onFailure(err -> logger.error("Event store creation failed", err))
                                    .mapEmpty();
                        } else {
                            // CRITICAL: If event stores were requested but template failed, this is an
                            // error!
                            if (!request.getEventStores().isEmpty()) {
                                String errorMsg = String.format(
                                        "Cannot create event stores [%s] because database template creation failed due to insufficient permissions. "
                                                +
                                                "Event store tables require bitemporal.event_store_template which could not be created. "
                                                +
                                                "Grant CREATE EXTENSION permission to the database user or remove event store configuration.",
                                        request.getEventStores().stream()
                                                .map(EventStoreConfig::getEventStoreName)
                                                .collect(Collectors.joining(", ")));
                                logger.error(errorMsg);
                                return Future.failedFuture(new IllegalStateException(errorMsg));
                            }
                            logger.info("No event stores requested, minimal core schema is sufficient");
                            return Future.succeededFuture();
                        }
                    })
                    .onSuccess(v -> logger.debug("All schema templates applied successfully"))
                    .onFailure(err -> logger.error("Schema template application failed: {}", err.getMessage()));
        })
                .onSuccess(v -> logger.debug("applySchemaTemplates completed"))
                .onFailure(err -> logger.error("applySchemaTemplates failed", err))
                .map(v -> request);
    }

    /**
     * Records the single self-identifying metadata row for a setup: "this schema IS setup X".
     *
     * <p>The setupId is otherwise an in-memory-only label. Persisting it here (idempotently) makes the
     * schema recognisable on connect and lets the estate registry be cross-checked against the databases.
     * The schema name is a validated PostgreSQL identifier (checked in createCompleteSetup), so it is safe
     * to interpolate as the table qualifier; all values are bound as parameters.
     */
    private Future<Void> insertSetupMetadata(SqlConnection connection, DatabaseSetupRequest request) {
        String schema = request.getDatabaseConfig().getSchema();
        String sql = "INSERT INTO " + schema + ".peegeeq_setup_metadata (setup_id, schema_name) "
                + "VALUES ($1, $2) ON CONFLICT (setup_id) DO NOTHING";
        return connection.preparedQuery(sql)
                .execute(Tuple.of(request.getSetupId(), schema))
                .onSuccess(v -> logger.debug("Recorded setup metadata row for setup '{}' in schema '{}'",
                        request.getSetupId(), schema))
                .onFailure(err -> logger.error("Failed to record setup metadata for setup '{}': {}",
                        request.getSetupId(), err.getMessage(), err))
                .mapEmpty();
    }

    /**
     * Records one row in the self-describing object registry for a provisioned queue or event store.
     *
     * <p>Native and outbox queues produce byte-identical DDL, so an object's implementation kind and full
     * config are not recoverable from table shapes. This row captures both explicitly so
     * connectToExistingSetup can rebuild the object with the exact kind + config. Run on the same
     * connection that creates the object; the config is serialised with {@link #registryMapper}. On a
     * name conflict the row is UPSERTed (kind + config refreshed) so re-provisioning stays truthful.
     *
     * @param kind resolved implementation kind — one of {@code native}, {@code outbox}, {@code bitemporal}
     * @param config the {@link QueueConfig} or {@link EventStoreConfig} describing the object
     */
    private Future<Void> insertObjectRegistry(SqlConnection connection, String schema, String objectName,
                                              String kind, Object config) {
        String configJson;
        try {
            configJson = registryMapper.writeValueAsString(config);
        } catch (Exception e) {
            return Future.failedFuture(new RuntimeException(
                    "Failed to serialise config for object registry entry '" + objectName + "'", e));
        }
        // Bind the config as a Vert.x JsonObject so it is stored as a JSONB *object*. Binding the raw
        // String instead would be JSON-encoded by the client (quoted) and stored double-encoded as a JSON
        // string, which then fails to deserialise back into QueueConfig/EventStoreConfig on reconnect.
        JsonObject configObject = new JsonObject(configJson);
        // Upsert on re-provisioning so the recorded kind/config stay a faithful source of truth for
        // reconstitution (created_at is preserved — only kind + config are refreshed).
        String sql = "INSERT INTO " + schema + ".peegeeq_object_registry (object_name, kind, config) "
                + "VALUES ($1, $2, $3) "
                + "ON CONFLICT (object_name) DO UPDATE SET kind = EXCLUDED.kind, config = EXCLUDED.config";
        return connection.preparedQuery(sql)
                .execute(Tuple.of(objectName, kind, configObject))
                .onSuccess(v -> logger.debug("Registered object '{}' (kind={}) in object registry for schema '{}'",
                        objectName, kind, schema))
                .onFailure(err -> logger.error("Failed to register object '{}' (kind={}) in object registry: {}",
                        objectName, kind, err.getMessage(), err))
                .mapEmpty();
    }

    /**
     * Removes an object's row from the self-describing object registry, keeping it in step with physical
     * reality when a queue or event store is dropped. Idempotent — a missing row is a no-op. Run in the
     * same transaction that drops the object so the drop and the de-registration commit together.
     */
    private Future<Void> deleteObjectRegistry(SqlConnection connection, String schema, String objectName) {
        String sql = "DELETE FROM " + schema + ".peegeeq_object_registry WHERE object_name = $1";
        return connection.preparedQuery(sql)
                .execute(Tuple.of(objectName))
                .onSuccess(v -> logger.debug("Removed object '{}' from object registry for schema '{}'",
                        objectName, schema))
                .onFailure(err -> logger.error("Failed to remove object '{}' from object registry: {}",
                        objectName, err.getMessage(), err))
                .mapEmpty();
    }

    /**
     * Writes one self-describing object-registry row per provisioned queue, recording the resolved
     * implementation kind (native/outbox) and full config.
     *
     * <p>Unlike event stores — whose kind is known at DDL time — a queue's kind is only resolved once the
     * manager has started and its factory providers are registered (createCompleteSetup step 4). This runs
     * after factory creation, on a short-lived pool against the setup's database, so the recorded kind is
     * exactly the one used to build the factory. No queues (or none with a resolvable kind) is a no-op.
     */
    private Future<Void> persistQueueRegistry(DatabaseConfig dbConfig, Map<String, QueueConfig> queueConfigs,
                                              Map<String, String> resolvedKinds) {
        if (resolvedKinds == null || resolvedKinds.isEmpty()) {
            return Future.succeededFuture();
        }

        // withTransaction so all N per-queue registry rows commit together — a mid-chain failure must not
        // leave a partially-written registry (the object registry is the source of truth for reconnection).
        return admin.withTransaction(dbConfig, connection -> {
            Future<Void> chain = Future.succeededFuture();
            for (Map.Entry<String, String> entry : resolvedKinds.entrySet()) {
                String queueName = entry.getKey();
                String kind = entry.getValue();
                QueueConfig config = queueConfigs != null ? queueConfigs.get(queueName) : null;
                chain = chain.compose(v -> insertObjectRegistry(connection, dbConfig.getSchema(),
                        queueName, kind, config));
            }
            return chain;
        })
                .onFailure(err -> logger.error("Failed to persist queue registry rows for schema '{}': {}",
                        dbConfig.getSchema(), err.getMessage(), err));
    }

    private Future<Void> verifyTemplatesExist(SqlConnection connection, String schema) {
        String checkTemplatesSQL = """
                SELECT
                    current_database() as db_name,
                    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = $1 AND table_name = 'queue_template') as queue_exists,
                    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = $1 AND table_name = 'event_store_template') as event_store_exists
                """;

        return connection.preparedQuery(checkTemplatesSQL).execute(Tuple.of(schema))
                .compose(rowSet -> {
                    if (rowSet.size() == 0) {
                        return Future.failedFuture(
                                new IllegalStateException("Templates not found: Failed to verify template existence"));
                    }
                    var row = rowSet.iterator().next();
                    String dbName = row.getString("db_name");
                    boolean queueExists = row.getBoolean("queue_exists");
                    boolean eventStoreExists = row.getBoolean("event_store_exists");

                    if (!queueExists || !eventStoreExists) {
                        String msg = String.format(
                                "Templates not found in database %s: queue_template=%b, event_store_template=%b. " +
                                        "This usually means CREATE EXTENSION failed silently due to insufficient permissions.",
                                dbName, queueExists, eventStoreExists);
                        logger.error(msg);
                        return Future.failedFuture(new IllegalStateException(msg));
                    }

                    logger.debug(
                            "Template verification successful in database {}: queue_template and event_store_template both exist",
                            dbName);
                    return Future.succeededFuture();
                });
    }





    @Override
    public Future<Void> destroySetup(String setupId) {
        try {
            DatabaseSetupResult setup = activeSetups.remove(setupId);
            DatabaseConfig dbConfig = setupDatabaseConfigs.remove(setupId);
            PeeGeeQManager manager = activeManagers.remove(setupId);

            if (setup == null && manager == null && dbConfig == null) {
                logger.info("Setup {} not found or already destroyed", setupId);
                return Future.succeededFuture();
            }

            // Close every setup-owned resource best-effort — each close's Future is kept succeeded so the
            // composite completes and everything is attempted — but capture the first failure and re-raise
            // it at the end instead of erasing it: a failed close usually means a leaked database connection,
            // and hiding it defers the problem to a later "too many clients" cascade. (The re-raise happens
            // INSIDE the manager-close transform, not as a continuation chained AFTER it — the per-setup
            // Vert.x is closed by closeReactive, so a chained continuation would be dropped.)
            final AtomicReference<Throwable> firstCloseError = new AtomicReference<>();
            Future<Void> closeResourcesFuture;
            if (setup != null) {
                List<Future<Void>> closes = new ArrayList<>();
                if (setup.getQueueFactories() != null) {
                    setup.getQueueFactories().values().forEach(factory ->
                            closes.add(closeCapturingThrow(() -> factory.close())
                                    .onFailure(e -> {
                                        logger.error("Failed to close queue factory for setup {}: {}",
                                                setupId, e.getMessage(), e);
                                        firstCloseError.compareAndSet(null, e);
                                    })
                                    .transform(ar -> Future.<Void>succeededFuture())));
                }
                if (setup.getEventStores() != null) {
                    setup.getEventStores().values().forEach(store ->
                            closes.add(closeCapturingThrow(() -> store.close())
                                    .onFailure(e -> {
                                        logger.error("Failed to close event store for setup {}: {}",
                                                setupId, e.getMessage(), e);
                                        firstCloseError.compareAndSet(null, e);
                                    })
                                    .transform(ar -> Future.<Void>succeededFuture())));
                }
                closeResourcesFuture = closes.isEmpty()
                        ? Future.succeededFuture()
                        : Future.all(closes).mapEmpty();
            } else {
                closeResourcesFuture = Future.succeededFuture();
            }

            Future<Void> shutdownFuture;

            // Close setup-owned resources before shutting down the manager so resource
            // cleanup can still use its Vert.x and database lifecycle safely.
            if (manager != null) {
                shutdownFuture = closeResourcesFuture.compose(v -> {
                    logger.info("Closing PeeGeeQManager for setup: {}", setupId);
                    return manager.closeReactive()
                            .onSuccess(ignored -> logger.info("PeeGeeQManager closed successfully for setup: {}", setupId))
                            .onFailure(error -> {
                                logger.error("Failed to close PeeGeeQManager for setup: {}", setupId, error);
                                firstCloseError.compareAndSet(null, error);
                            })
                            .transform(ar -> {
                                Throwable err = firstCloseError.get();
                                return err != null ? Future.<Void>failedFuture(err) : Future.<Void>succeededFuture();
                            });
                });
            } else {
                shutdownFuture = closeResourcesFuture.transform(ar -> {
                    Throwable err = firstCloseError.get();
                    return err != null ? Future.<Void>failedFuture(err) : Future.<Void>succeededFuture();
                });
            }

            return shutdownFuture;
        } catch (Exception e) {
            return Future.failedFuture(new RuntimeException("Failed to destroy setup: " + setupId, e));
        }
    }

    /**
     * Invokes one resource's close call and turns a synchronous throw, a null resource, or a null
     * returned Future into a failed Future. destroySetup has already removed the setup from the
     * service's maps when it closes resources, so one resource must not stop the manager close
     * that follows.
     */
    private static Future<Void> closeCapturingThrow(Supplier<Future<Void>> closeCall) {
        try {
            Future<Void> closing = closeCall.get();
            if (closing == null) {
                return Future.failedFuture(new IllegalStateException("close() returned null instead of a Future"));
            }
            return closing;
        } catch (RuntimeException e) {
            return Future.failedFuture(e);
        }
    }

    @Override
    public Future<Void> detachSetup(String setupId) {
        // Detach = stop + forget: release the in-memory binding (destroySetup is non-destructive),
        // then remove the durable registry row so the setup does not resurrect on the next reload.
        return destroySetup(setupId).compose(v -> {
            if (bindingRegistry == null) {
                return Future.succeededFuture();
            }
            return registryReady().compose(r -> bindingRegistry.deleteBinding(setupId));
        });
    }

    @Override
    public Future<SetupReloadReport> reloadPersistedSetups() {
        if (bindingRegistry == null) {
            return Future.failedFuture(new IllegalStateException(
                    "reloadPersistedSetups requires a configured binding registry"));
        }
        List<String> reconnected = new ArrayList<>();
        Map<String, String> skipped = new LinkedHashMap<>();
        return registryReady()
                .compose(v -> bindingRegistry.listBindings())
                .compose(bindings -> {
                    logger.info("Reloading {} persisted setup binding(s)", bindings.size());
                    Future<Void> chain = Future.succeededFuture();
                    for (SetupBinding binding : bindings) {
                        chain = chain.compose(x -> reloadOne(binding)
                                .onSuccess(reconnected::add)
                                // Skip-and-log is the reload contract: one bad binding (database
                                // unreachable, schema gone, credential unresolvable) must not abort
                                // the others. The failure is recorded as report data, not erased.
                                .transform(ar -> {
                                    if (ar.failed()) {
                                        String reason = deepestMessage(ar.cause());
                                        logger.error("Skipping persisted setup '{}' during reload: {}",
                                                binding.setupId(), reason, ar.cause());
                                        skipped.put(binding.setupId(), reason);
                                    }
                                    return Future.<Void>succeededFuture();
                                }));
                    }
                    return chain;
                })
                .map(v -> new SetupReloadReport(reconnected, skipped));
    }

    /** Resolves the binding's credential and re-establishes the setup via connectToExistingSetup. */
    private Future<String> reloadOne(SetupBinding binding) {
        return credentialProvider.resolvePassword(binding.credentialRef())
                .compose(password -> {
                    DatabaseConfig config = new DatabaseConfig.Builder()
                            .host(binding.host())
                            .port(binding.port())
                            .databaseName(binding.databaseName())
                            .username(binding.username())
                            .password(password)
                            .schema(binding.schemaName())
                            .sslEnabled(binding.sslEnabled())
                            .poolConfig(binding.poolConfig())
                            .build();
                    DatabaseSetupRequest request = new DatabaseSetupRequest(
                            binding.setupId(), config, List.of(), List.of(), Map.of());
                    return connectToExistingSetup(request).map(DatabaseSetupResult::getSetupId);
                });
    }

    /**
     * Lazily ensures the binding-registry schema exists (idempotent CREATE ... IF NOT EXISTS).
     * Memoised so the DDL round-trip runs once per service instance; a failed attempt is retried
     * on the next call rather than cached. Only called when {@link #bindingRegistry} is non-null.
     */
    private synchronized Future<Void> registryReady() {
        if (registryReadyFuture == null || registryReadyFuture.failed()) {
            registryReadyFuture = bindingRegistry.ensureSchema();
        }
        return registryReadyFuture;
    }

    /**
     * Persists the setup's binding when the request opted in. Requested persistence without a
     * configured registry fails loudly — a "remembered" setup whose binding was silently never
     * written would violate the no-error-swallowing rule. Runs after the setup is ACTIVE; a
     * persist failure fails the operation, whose existing failure path then detaches the setup,
     * making the outcome atomic: active-and-persisted, or neither.
     */
    private Future<Void> maybePersistBinding(DatabaseSetupRequest request, String setupId) {
        if (!request.isPersistBinding()) {
            return Future.succeededFuture();
        }
        if (bindingRegistry == null) {
            return Future.failedFuture(new IllegalStateException(
                    "persistBinding was requested for setup '" + setupId
                            + "' but no binding registry is configured on this service"));
        }
        DatabaseConfig db = request.getDatabaseConfig();
        SetupBinding binding = new SetupBinding(setupId, db.getHost(), db.getPort(),
                db.getDatabaseName(), db.getSchema(), db.getUsername(), db.isSslEnabled(),
                request.getCredentialRef(), db.getPoolConfig());
        return registryReady().compose(v -> bindingRegistry.saveBinding(binding));
    }

    /** Deepest non-blank message in the cause chain — the most specific reason for a skip entry. */
    private static String deepestMessage(Throwable error) {
        String message = null;
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                message = t.getMessage();
            }
        }
        return (message != null) ? message : error.getClass().getSimpleName();
    }

    @Override
    public Future<Void> dropSetupDatabase(String setupId, String confirmDatabaseName) {
        DatabaseConfig dbConfig = setupDatabaseConfigs.get(setupId);
        if (dbConfig == null) {
            logger.debug("Setup not found for drop: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }
        final String actualDbName = dbConfig.getDatabaseName();

        // Guard: type-to-confirm. Refuse (dropping nothing) unless the caller re-supplied the exact
        // database name. This defeats accidental / replayed / copy-pasted destructive calls.
        if (confirmDatabaseName == null || !confirmDatabaseName.equals(actualDbName)) {
            logger.warn("Refusing to drop database for setup '{}': confirmation name mismatch", setupId);
            return Future.failedFuture(new IllegalArgumentException(
                    "Database name confirmation mismatch — to drop the database for setup '" + setupId
                            + "' you must confirm its exact database name."));
        }

        logger.warn("DESTRUCTIVE: dropping database '{}' for setup '{}' (confirmed) — this is irreversible.",
                actualDbName, setupId);

        // Drop FIRST on the service's infra Vert.x. dropDatabaseFromAdmin's WITH (FORCE) drain terminates
        // any live connections (including this setup's manager), so no prior detach is required for safety.
        // Detach the now-dead in-memory binding afterwards as best-effort cleanup: destroySetup removes the
        // in-memory maps synchronously, and we OBSERVE (never chain further work on) its async manager-close
        // — chaining on it would dispatch the continuation to the closed per-setup Vert.x and drop it.
        return templateManager.dropDatabaseFromAdmin(
                        dbConfig.getHost(), dbConfig.getPort(), dbConfig.getUsername(), dbConfig.getPassword(),
                        actualDbName, dbConfig.isSslEnabled())
                .onSuccess(v -> {
                    logger.warn("DESTRUCTIVE: database '{}' for setup '{}' dropped.", actualDbName, setupId);
                    detachSetup(setupId).onFailure(err -> logger.warn(
                            "Detach cleanup after drop failed for setup '{}' (database already dropped): {}",
                            setupId, err.getMessage()));
                })
                .onFailure(err -> logger.error("Failed to drop database '{}' for setup '{}'",
                        actualDbName, setupId, err));
    }

    @Override
    public Future<DatabaseSetupStatus> getSetupStatus(String setupId) {
        DatabaseSetupResult setup = activeSetups.get(setupId);
        if (setup == null) {
            logger.debug("Setup not found: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }
        return Future.succeededFuture(setup.getStatus());
    }

    @Override
    public Future<DatabaseSetupResult> getSetupResult(String setupId) {
        DatabaseSetupResult setup = activeSetups.get(setupId);
        if (setup == null) {
            logger.debug("Setup not found: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }
        return Future.succeededFuture(setup);
    }

    @Override
    public <T> Future<T> withAdminConnection(String setupId,
            BiFunction<DatabaseConfig, SqlConnection, Future<T>> work) {
        return getDatabaseConfig(setupId).compose(db ->
                admin.withConnection(db, connection -> work.apply(db, connection)));
    }

    @Override
    public Future<DatabaseConfig> getDatabaseConfig(String setupId) {
        DatabaseConfig config = setupDatabaseConfigs.get(setupId);
        if (config == null) {
            logger.debug("Database config not found for setup: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }
        return Future.succeededFuture(config);
    }

    @Override
    public Future<Void> addQueue(String setupId, QueueConfig queueConfig) {
        return changeQueue(setupId, queueConfig.getQueueName(), () -> registerQueue(setupId, queueConfig));
    }

    private Future<Void> changeQueue(String setupId, String name, Supplier<Future<Void>> change) {
        var key = new QueueKey(setupId, name);
        if (!changingQueues.add(key)) {
            return Future.failedFuture(new IllegalStateException("Queue change already in progress: " + name));
        }
        return Future.succeededFuture().compose(v -> change.get()).andThen(done -> changingQueues.remove(key));
    }

    @Override
    public Future<Void> removeQueue(String setupId, String queueName) {
        return changeQueue(setupId, queueName, () -> unregisterQueue(setupId, queueName));
    }

    private Future<Void> unregisterQueue(String setupId, String name) {
        var setup = activeSetups.get(setupId);
        var db = setupDatabaseConfigs.get(setupId);
        var manager = activeManagers.get(setupId);
        if (setup == null || db == null || manager == null || setup.getStatus() != DatabaseSetupStatus.ACTIVE) {
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }
        var factory = setup.getQueueFactories().get(name);
        var config = setup.getQueueConfig(name);
        if (factory == null || config == null) {
            return Future.failedFuture(new java.util.NoSuchElementException("Queue not found: " + name));
        }
        // Roll back the registration change on a failed close. Never delete message rows.
        var closing = new AtomicBoolean();
        // A subscription's message id belongs to the original implementation's table.
        // Keep only its kind and a deletion marker until the queue is registered again.
        String sql = """
                WITH retained AS (
                    UPDATE %1$s.peegeeq_object_registry
                    SET config = jsonb_build_object('deleted', true)
                    WHERE object_name = $1 AND kind <> 'bitemporal'
                      AND EXISTS (SELECT 1 FROM %1$s.outbox_topic_subscriptions WHERE topic = $1)
                    RETURNING object_name
                ), removed AS (
                    DELETE FROM %1$s.peegeeq_object_registry
                    WHERE object_name = $1 AND kind <> 'bitemporal'
                      AND NOT EXISTS (SELECT 1 FROM retained)
                    RETURNING object_name
                )
                SELECT object_name FROM retained UNION ALL SELECT object_name FROM removed
                """.formatted(db.getSchema());
        return admin.withTransaction(db, conn -> conn.preparedQuery(sql).execute(Tuple.of(name))
                .compose(rows -> {
                    if (rows.size() != 1) {
                        return Future.failedFuture(new IllegalStateException("Queue registration missing: " + name));
                    }
                    closing.set(true);
                    return closeCapturingThrow(factory::close);
                })).transform(outcome -> {
            if (outcome.succeeded()) {
                setup.getQueueFactories().remove(name, factory);
                setup.getQueueConfigs().remove(name, config);
                return Future.succeededFuture();
            }
            // Native factories cache their close result. Retrying requires a fresh factory.
            if (closing.get() && activeSetups.get(setupId) == setup) {
                try {
                    var replacement = createQueueFactories(manager, List.of(config)).get(name);
                    setup.getQueueFactories().put(name, java.util.Objects.requireNonNull(replacement));
                } catch (RuntimeException restoreFailure) {
                    logger.error("Cannot restore queue {} after failed unregister", name, restoreFailure);
                    outcome.cause().addSuppressed(restoreFailure);
                }
            }
            return Future.failedFuture(outcome.cause());
        });
    }

    private Future<Void> registerQueue(String setupId, QueueConfig queueConfig) {
        // Validate queue name using PostgreSqlIdentifierValidator
        String queueName = queueConfig.getQueueName();
        try {
            dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator.validate(queueName, "Queue");
            logger.debug("Queue name validation passed: {}", queueName);
        } catch (IllegalArgumentException e) {
            logger.error("Queue name validation failed: {}", e.getMessage());
            return Future.failedFuture(e);
        }

        DatabaseSetupResult setup = activeSetups.get(setupId);
        DatabaseConfig dbConfig = setupDatabaseConfigs.get(setupId);
        PeeGeeQManager manager = activeManagers.get(setupId);

        if (setup == null || dbConfig == null || manager == null) {
            logger.debug("Setup not found: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }

        // The implementation type that this call gives the queue: the requested type, otherwise the
        // best available type. It is read before anything is changed.
        String requestedType = queueConfig.getImplementationType();
        Optional<String> newKind = requestedType != null && !requestedType.isEmpty()
                ? Optional.of(requestedType)
                : manager.getQueueFactoryProvider().getBestAvailableType();

        // Create queue table using reactive SQL template with stored database config
        return admin.withTransaction(dbConfig, connection -> {
            Map<String, String> params = Map.of(
                    "queueName", queueConfig.getQueueName(),
                    "schema", dbConfig.getSchema());
            // The refusal comes first, so a refused change leaves the queue as it was.
            return refuseImplementationChangeWithSubscriptions(connection, dbConfig.getSchema(), queueName, newKind)
                    .compose(v -> templateProcessor.applyTemplate(connection, "queue", params));
        })
                .compose(result -> {
                    // After the table is created, create the QueueFactory (resolves the native/outbox kind).
                    logger.info("Creating queue factory for queue: {} in setup: {}",
                               queueConfig.getQueueName(), setupId);

                    Map<String, QueueConfig> newConfigs = new HashMap<>();
                    Map<String, String> resolvedKinds = new HashMap<>();
                    Map<String, QueueFactory> newFactories = createQueueFactories(manager, List.of(queueConfig), newConfigs, resolvedKinds);

                    if (newFactories.isEmpty()) {
                        logger.warn("No queue factories were created for queue: {}", queueConfig.getQueueName());
                        return Future.<Void>failedFuture(new RuntimeException("Failed to create queue '"
                                + queueConfig.getQueueName() + "' in setup '" + setupId
                                + "': No queue factories were created"));
                    }
                    QueueFactory newFactory = newFactories.get(queueConfig.getQueueName());
                    if (newFactory == null) {
                        logger.warn("Queue factory was not created for queue: {}", queueConfig.getQueueName());
                        return Future.<Void>failedFuture(new RuntimeException("Failed to create queue '"
                                + queueConfig.getQueueName() + "' in setup '" + setupId
                                + "': Queue factory was not created"));
                    }

                    // Record the resolved kind in the object registry BEFORE mutating in-memory setup state,
                    // so a registry-write failure never leaves the queue live in memory but absent from the
                    // registry. (The registry row is written on a separate connection from the queue DDL
                    // above — the resolved kind is only known after factory creation — so the two are not in
                    // one transaction; on create this is covered by create-failure teardown, and a dynamic
                    // add that fails here leaves the table but no in-memory factory, so a re-add reconciles.)
                    return persistQueueRegistry(dbConfig, newConfigs, resolvedKinds)
                            .map(v -> {
                                setup.getQueueFactories().put(queueConfig.getQueueName(), newFactory);
                                newConfigs.forEach(setup::putQueueConfig);
                                logger.info("Added queue factory for '{}' to setup '{}'. Total factories: {}",
                                           queueConfig.getQueueName(), setupId, setup.getQueueFactories().size());
                                return (Void) null;
                            });
                });
    }

    /**
     * Fails when the queue is registered with another implementation type and consumer groups
     * are subscribed to it.
     *
     * <p>The start bound of a subscription is a message id in the message table of the queue
     * implementation. Nothing stored with the subscription names that table: it is derived from
     * the implementation type of the queue. A change of the implementation type would make
     * every stored bound of the queue name a message in another table.</p>
     *
     * @param newKind the implementation type that the call gives the queue, or empty when the
     *                call names none and no implementation is registered
     */
    private Future<Void> refuseImplementationChangeWithSubscriptions(SqlConnection connection, String schema,
                                                                     String queueName, Optional<String> newKind) {
        if (newKind.isEmpty()) {
            return Future.succeededFuture();
        }
        String sql = "SELECT r.kind, (SELECT COUNT(*) FROM " + schema + ".outbox_topic_subscriptions s "
                + "WHERE s.topic = r.object_name) AS subscription_count "
                + "FROM " + schema + ".peegeeq_object_registry r WHERE r.object_name = $1";
        return connection.preparedQuery(sql)
                .execute(Tuple.of(queueName))
                .onFailure(err -> logger.error("Failed to read the registered implementation type of queue '{}': {}",
                        queueName, err.getMessage(), err))
                .compose(rows -> {
                    if (rows.size() == 0) {
                        // The queue is not registered. There is no implementation type to change.
                        return Future.<Void>succeededFuture();
                    }
                    Row row = rows.iterator().next();
                    String registeredKind = row.getString("kind");
                    long subscriptionCount = row.getLong("subscription_count");
                    if (!isRefusedImplementationChange(registeredKind, newKind.get(), subscriptionCount)) {
                        return Future.<Void>succeededFuture();
                    }
                    String message = "Cannot change the implementation type of queue '" + queueName + "' from '"
                            + registeredKind + "' to '" + newKind.get() + "': the queue has "
                            + subscriptionCount + " subscription(s)";
                    logger.warn("{}", message);
                    return Future.<Void>failedFuture(new QueueImplementationChangeException(message));
                });
    }

    /**
     * A queue that has subscriptions keeps its implementation type. A queue without
     * subscriptions, and a call that names the registered type, are not refused.
     */
    static boolean isRefusedImplementationChange(String registeredKind, String newKind, long subscriptionCount) {
        return subscriptionCount > 0 && !registeredKind.equals(newKind);
    }

    @Override
    public Future<Void> addEventStore(String setupId, EventStoreConfig eventStoreConfig) {
        // Validate event store table name using PostgreSqlIdentifierValidator
        String tableName = eventStoreConfig.getTableName();
        try {
            dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator.validate(tableName, "Event store table");
            logger.debug("Event store table name validation passed: {}", tableName);
        } catch (IllegalArgumentException e) {
            logger.error("Event store table name validation failed: {}", e.getMessage());
            return Future.failedFuture(e);
        }

        DatabaseSetupResult setup = activeSetups.get(setupId);
        DatabaseConfig dbConfig = setupDatabaseConfigs.get(setupId);
        PeeGeeQManager manager = activeManagers.get(setupId);

        if (setup == null || dbConfig == null || manager == null) {
            logger.debug("Setup not found: {}", setupId);
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }

        // Create event store table using reactive SQL template with stored database
        // config
        return admin.withTransaction(dbConfig, connection -> {
            Map<String, String> params = Map.of(
                    "tableName", eventStoreConfig.getTableName(),
                    "schema", dbConfig.getSchema(),
                    "notificationPrefix", eventStoreConfig.getNotificationPrefix());
            return templateProcessor.applyTemplate(connection, "eventstore", params)
                    .compose(v -> eventStoreConfig.isAggregateSummaryEnabled()
                            ? templateProcessor.applyTemplate(connection, "eventstore-aggregate-summary", params)
                            : Future.succeededFuture())
                    // Record the event store in the object registry in the SAME transaction as the DDL
                    // (kind is always 'bitemporal'), so the table and its registry row commit together.
                    .compose(v -> insertObjectRegistry(connection, dbConfig.getSchema(),
                            eventStoreConfig.getTableName(), "bitemporal", eventStoreConfig));
        })

                .<Void>map(result -> {
                    // After table is created, create and register the EventStore
                    logger.info("Creating event store for: {} in setup: {}",
                            eventStoreConfig.getEventStoreName(), setupId);

                    // Create the event store factory from provider if available
                    Optional<EventStoreFactory> eventStoreFactory = eventStoreFactoryProvider
                            .map(provider -> provider.apply(manager));

                    if (eventStoreFactory.isPresent()) {
                        Map<String, EventStore<?>> newStores = createEventStores(manager, List.of(eventStoreConfig),
                                eventStoreFactory);
                        if (!newStores.isEmpty()) {
                            EventStore<?> newStore = newStores.get(eventStoreConfig.getEventStoreName());
                            if (newStore != null) {
                                setup.getEventStores().put(eventStoreConfig.getEventStoreName(), newStore);
                                eventStoreConfigs.computeIfAbsent(setupId, k -> new ConcurrentHashMap<>())
                                        .put(eventStoreConfig.getEventStoreName(), eventStoreConfig);
                                logger.info("Added event store '{}' to setup '{}'. Total stores: {}",
                                        eventStoreConfig.getEventStoreName(), setupId, setup.getEventStores().size());
                            }
                        }
                    }
                    return null;
                })
                .onFailure(error ->
                    logger.error("Failed to add event store '{}' to setup '{}': {}",
                            eventStoreConfig.getEventStoreName(), setupId, error.getMessage(), error))
                .transform(ar -> {
                    if (ar.failed()) {
                        return Future.failedFuture(
                            new RuntimeException("Failed to add event store '" + eventStoreConfig.getEventStoreName()
                                    + "' to setup '" + setupId + "'", ar.cause()));
                    }
                    return Future.succeededFuture(ar.result());
                });
    }

    @Override
    public Future<Void> removeEventStore(String setupId, String storeName) {
        DatabaseSetupResult setup = activeSetups.get(setupId);
        DatabaseConfig dbConfig = setupDatabaseConfigs.get(setupId);

        if (setup == null || dbConfig == null) {
            return Future.failedFuture(new SetupNotFoundException("Setup not found: " + setupId));
        }

        EventStore<?> store = setup.getEventStores().get(storeName);
        if (store == null) {
            return Future.failedFuture(new IllegalArgumentException("Event store not found: " + storeName));
        }

        Map<String, EventStoreConfig> configs = eventStoreConfigs.getOrDefault(setupId, Map.of());
        EventStoreConfig config = configs.get(storeName);
        String tableName = config != null ? config.getTableName()
                : storeName.replaceAll("-", "_") + "_events";
        String schema = dbConfig.getSchema();

        // Validate the resolved table name before it is interpolated into the DROP statements below.
        // When no stored config is available the name is derived from the raw store name, which — unlike
        // addEventStore's input — has not otherwise been validated as a safe PostgreSQL identifier.
        try {
            dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator.validate(tableName, "Event store table");
        } catch (IllegalArgumentException e) {
            logger.error("Event store table name validation failed for removal: {}", e.getMessage());
            return Future.failedFuture(e);
        }

        logger.info("Removing event store '{}' (table: {}.{}) from setup '{}'",
                storeName, schema, tableName, setupId);

        return store.close()
                .compose(v -> admin.withTransaction(dbConfig, conn ->
                        conn.query("DROP TABLE IF EXISTS " + dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator
                                        .qualify(schema, tableName + "_aggregate_summary") + " CASCADE").execute()
                                .compose(r -> conn.query("DROP TABLE IF EXISTS " + dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator
                                        .qualify(schema, tableName) + " CASCADE").execute())
                                // Keep the self-describing registry in step with the dropped table — same
                                // transaction, so the drop and the de-registration commit or roll back together.
                                .compose(r -> deleteObjectRegistry(conn, schema, tableName))
                ))
                .map(v -> {
                    setup.getEventStores().remove(storeName);
                    Map<String, EventStoreConfig> cfgMap = eventStoreConfigs.get(setupId);
                    if (cfgMap != null) cfgMap.remove(storeName);
                    logger.info("Event store '{}' removed from setup '{}'", storeName, setupId);
                    return (Void) null;
                })
                .onFailure(e -> logger.error("Failed to remove event store '{}' from setup '{}': {}",
                        storeName, setupId, e.getMessage(), e));
    }

    private static void validateOptions(DatabaseSetupRequest request) {
        if (!request.getAdditionalProperties().isEmpty()) {
            throw new IllegalArgumentException("Unsupported additionalProperties. Use databaseConfig.poolConfig.");
        }
        var db = request.getDatabaseConfig();
        if (db.getUsername() == null || db.getUsername().isBlank() || db.getPassword() == null) {
            throw new IllegalArgumentException("Database username and password are required");
        }
        if (db.getPoolConfig() != null) db.getPoolConfig().validateForSetup();
    }

    private static PeeGeeQConfiguration createConfiguration(DatabaseSetupRequest request, String setupId) {
        validateOptions(request);
        DatabaseConfig db = request.getDatabaseConfig();
        Properties settings = new Properties();
        settings.setProperty("peegeeq.database.host", db.getHost());
        settings.setProperty("peegeeq.database.port", Integer.toString(db.getPort()));
        settings.setProperty("peegeeq.database.name", db.getDatabaseName());
        settings.setProperty("peegeeq.database.username", db.getUsername());
        settings.setProperty("peegeeq.database.password", db.getPassword());
        settings.setProperty("peegeeq.database.schema", db.getSchema());
        settings.setProperty("peegeeq.database.ssl.enabled", Boolean.toString(db.isSslEnabled()));
        var pool = db.getPoolConfig();
        if (pool != null) {
            settings.setProperty("peegeeq.database.pool.max-size", Integer.toString(pool.getMaxSize()));
            setPoolDuration(settings, "connection-timeout-ms", pool.getConnectionTimeout());
            setPoolDuration(settings, "idle-timeout-ms", pool.getIdleTimeout());
            setPoolDuration(settings, "max-lifetime-ms", pool.getMaxLifetime());
        }
        return new PeeGeeQConfiguration(setupId, settings);
    }

    private static void setPoolDuration(Properties settings, String key, java.time.Duration duration) {
        if (duration != null) settings.setProperty("peegeeq.database.pool." + key, Long.toString(duration.toMillis()));
    }

    private Map<String, QueueFactory> createQueueFactories(PeeGeeQManager manager, List<QueueConfig> queues) {
        return createQueueFactories(manager, queues, null, null);
    }

    private Map<String, QueueFactory> createQueueFactories(PeeGeeQManager manager, List<QueueConfig> queues,
                                                            Map<String, QueueConfig> configsByName) {
        return createQueueFactories(manager, queues, configsByName, null);
    }

    /**
     * Creates one factory per requested queue. Fails with an {@link IllegalStateException} when a
     * factory cannot be created or the provider returns null, so a caller never reports a setup
     * that is missing a requested queue.
     *
     * @param configsByName        if non-null, populated with the QueueConfig for each queue that got a factory
     * @param resolvedKindsByName  if non-null, populated with the RESOLVED implementation kind (native/outbox)
     *                             actually used to create each queue's factory — the value recorded in the
     *                             self-describing object registry, since it is not recoverable from table DDL
     */
    private Map<String, QueueFactory> createQueueFactories(PeeGeeQManager manager, List<QueueConfig> queues,
                                                            Map<String, QueueConfig> configsByName,
                                                            Map<String, String> resolvedKindsByName) {
        Map<String, QueueFactory> factories = new HashMap<>();

        logger.info("createQueueFactories called with queues: {}", queues != null ? queues.size() : "null");

        if (queues != null && !queues.isEmpty()) {
            // Get the queue factory provider from the manager
            var queueFactoryProvider = manager.getQueueFactoryProvider();
            var databaseService = manager.getDatabaseService();
            var configuration = manager.getConfiguration();

            // Determine the fallback type for queues that do not request a specific
            // implementation type. When no implementations are registered, only queues that
            // explicitly request an (unsupported) type can fail; queues without a request are
            // skipped, preserving the original behaviour.
            var bestAvailableType = queueFactoryProvider.getBestAvailableType();

            for (QueueConfig queueConfig : queues) {
                String requestedType = queueConfig.getImplementationType();

                // Resolve the per-queue implementation type: use the explicitly requested type
                // when present, otherwise fall back to the best available type.
                String implementationType;
                if (requestedType != null && !requestedType.isEmpty()) {
                    if (!queueFactoryProvider.isTypeSupported(requestedType)) {
                        // A specific type was requested but is not registered. Fail clearly
                        // instead of silently substituting a different implementation.
                        throw new IllegalArgumentException(
                                "Unsupported implementation type '" + requestedType + "' requested for queue '"
                                        + queueConfig.getQueueName() + "'. Supported types: "
                                        + queueFactoryProvider.getSupportedTypes());
                    }
                    implementationType = requestedType;
                } else if (bestAvailableType.isPresent()) {
                    implementationType = bestAvailableType.get();
                } else {
                    logger.info("No queue factory implementations available and no type requested for queue '{}'. " +
                            "Skipping queue factory creation. This is expected when running without " +
                            "peegeeq-native or peegeeq-outbox modules.", queueConfig.getQueueName());
                    continue;
                }

                try {
                    // Create a queue factory for this queue using the resolved type WITH configuration
                    Map<String, Object> factoryConfig = Map.of("peeGeeQConfiguration", configuration.forQueue(queueConfig));
                    QueueFactory factory = queueFactoryProvider.createFactory(implementationType, databaseService, factoryConfig);
                    if (factory == null) {
                        throw new IllegalStateException("Queue factory provider returned null for queue '"
                                + queueConfig.getQueueName() + "' (type '" + implementationType + "')");
                    }
                    factories.put(queueConfig.getQueueName(), factory);
                    if (configsByName != null) {
                        configsByName.put(queueConfig.getQueueName(), queueConfig);
                    }
                    if (resolvedKindsByName != null) {
                        resolvedKindsByName.put(queueConfig.getQueueName(), implementationType);
                    }

                    logger.info("Created {} queue factory for queue: {} with schema: {}", implementationType,
                            queueConfig.getQueueName(), configuration.getDatabaseConfig().getSchema());
                } catch (Exception e) {
                    logger.error("Failed to create queue factory for queue: {}", queueConfig.getQueueName(), e);
                    // A requested queue without a factory must fail the operation. Continuing here
                    // reported the setup ACTIVE with the queue missing.
                    // Factories already created for earlier queues are owned by no setup once this
                    // call fails, so close them here.
                    factories.forEach((createdQueueName, createdFactory) -> createdFactory.close()
                            .onFailure(closeError -> logger.error(
                                    "Failed to close queue factory for queue '{}' after a later factory failed: {}",
                                    createdQueueName, closeError.getMessage(), closeError)));
                    throw new IllegalStateException("Failed to create queue factory for queue '"
                            + queueConfig.getQueueName() + "' (type '" + implementationType + "')", e);
                }
            }
        }

        return factories;
    }

    /**
     * Check if the exception is a database creation conflict (expected in
     * concurrent scenarios).
     */
    private boolean isDatabaseCreationConflict(Throwable e) {
        if (e == null)
            return false;

        // A typed DatabaseCreationConflictException anywhere in the chain is authoritative — this is how
        // create's non-destructive "database already exists" refusal (DatabaseTemplateManager) surfaces,
        // and it does not depend on fragile message matching.
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DatabaseCreationConflictException) {
                return true;
            }
        }

        // Check the exception message for database conflict indicators
        String message = e.getMessage();
        if (message != null) {
            if (message.contains("duplicate key value violates unique constraint") ||
                    message.contains("pg_database_datname_index") ||
                    (message.contains("database") && message.contains("already exists"))) {
                return true;
            }
        }

        // Check nested causes (this is where PostgreSQL exceptions usually are)
        Throwable cause = e.getCause();
        while (cause != null) {
            String causeMessage = cause.getMessage();
            if (causeMessage != null) {
                if (causeMessage.contains("duplicate key value violates unique constraint") ||
                        causeMessage.contains("pg_database_datname_index") ||
                        (causeMessage.contains("database") && causeMessage.contains("already exists"))) {
                    return true;
                }
            }
            cause = cause.getCause();
        }

        return false;
    }

    private Map<String, EventStore<?>> createEventStores(PeeGeeQManager manager, List<EventStoreConfig> eventStores,
            Optional<EventStoreFactory> eventStoreFactory) {
        Map<String, EventStore<?>> stores = new HashMap<>();

        if (eventStores != null && !eventStores.isEmpty()) {
            if (eventStoreFactory.isPresent()) {
                EventStoreFactory factory = eventStoreFactory.get();
                logger.info("{} available, creating {} event store(s)",
                        factory.getFactoryName(), eventStores.size());

                for (EventStoreConfig eventStoreConfig : eventStores) {
                    try {
                        // Use unqualified table names and rely on connection-level search_path for
                        // multi-tenant schema isolation. The full config is passed so factories can
                        // honor per-store options (e.g. the aggregate summary).
                        String tableName = eventStoreConfig.getTableName();
                        EventStore<?> eventStore = factory.createEventStore(Object.class, eventStoreConfig);
                        if (eventStore == null) {
                            throw new IllegalStateException("Event store factory returned null for event store '"
                                    + eventStoreConfig.getEventStoreName() + "'");
                        }
                        stores.put(eventStoreConfig.getEventStoreName(), eventStore);

                        logger.info("Created event store '{}' using table '{}' (schema resolved via search_path)",
                                eventStoreConfig.getEventStoreName(),
                                tableName);
                    } catch (Exception e) {
                        logger.error("Failed to create event store for: {}", eventStoreConfig.getEventStoreName(), e);
                        // A requested event store that was not created must fail the operation.
                        // Continuing here reported the setup ACTIVE with the event store missing.
                        // Event stores already created for earlier entries are owned by no setup once
                        // this call fails, so close them here.
                        stores.forEach((createdStoreName, createdStore) -> createdStore.close()
                                .onFailure(closeError -> logger.error(
                                        "Failed to close event store '{}' after a later event store failed: {}",
                                        createdStoreName, closeError.getMessage(), closeError)));
                        throw new IllegalStateException("Failed to create event store '"
                                + eventStoreConfig.getEventStoreName() + "'", e);
                    }
                }
            } else {
                logger.info("No EventStoreFactory configured. " +
                        "Event stores will not be created. " +
                        "To enable EventStore support, inject an EventStoreFactory when creating PeeGeeQDatabaseSetupService.");
            }
        }

        return stores;
    }

    /**
     * Registers available queue factory implementations with the manager's factory
     * provider.
     * This method applies any factory registrations that were added via
     * addFactoryRegistration().
     * Subclasses can override to add additional factory implementations.
     */
    protected void registerAvailableQueueFactories(PeeGeeQManager manager) {
        if (factoryRegistrations.isEmpty()) {
            logger.debug("No factory registrations configured - no factories will be registered");
            return;
        }

        QueueFactoryRegistrar registrar = manager.getQueueFactoryRegistrar();
        logger.info("Applying {} factory registration(s) to manager", factoryRegistrations.size());

        for (Consumer<QueueFactoryRegistrar> registration : factoryRegistrations) {
            try {
                registration.accept(registrar);
            } catch (Exception e) {
                logger.error("Failed to apply factory registration: {}", e.getMessage(), e);
                // A registration that failed leaves its implementation type unavailable. Continuing
                // here let the setup start without a factory type its queues depend on.
                throw new IllegalStateException("Failed to apply queue factory registration", e);
            }
        }

        logger.info("Factory registrations applied. Available types: {}",
                manager.getQueueFactoryProvider().getSupportedTypes());
    }

    /**
     * Hook method for registering an event store factory with the manager.
     * Subclasses can override to customize factory registration.
     * 
     * @param manager The PeeGeeQ manager
     * @param factory The event store factory to register
     */
    protected void registerEventStoreFactory(PeeGeeQManager manager, EventStoreFactory factory) {
        // Base implementation does nothing - EventStore instances are created directly
        // Subclasses can override if they need custom registration logic
        logger.debug("Event store factory registered: {}", factory.getFactoryName());
    }

    @Override
    public Future<Set<String>> getAllActiveSetupIds() {
        return Future.succeededFuture(activeSetups.keySet());
    }

    // ========== ServiceProvider implementation ==========

    @Override
    public dev.mars.peegeeq.api.subscription.SubscriptionService getSubscriptionServiceForSetup(String setupId) {
        PeeGeeQManager manager = activeManagers.get(setupId);
        if (manager == null) {
            logger.debug("Manager not found for setupId: {}", setupId);
            return null;
        }
        return manager.createSubscriptionService();
    }

    @Override
    public dev.mars.peegeeq.api.deadletter.DeadLetterService getDeadLetterServiceForSetup(String setupId) {
        PeeGeeQManager manager = activeManagers.get(setupId);
        if (manager == null) {
            logger.debug("Manager not found for setupId: {}", setupId);
            return null;
        }
        return manager.getDeadLetterQueueManager();
    }

    @Override
    public dev.mars.peegeeq.api.health.HealthService getHealthServiceForSetup(String setupId) {
        PeeGeeQManager manager = activeManagers.get(setupId);
        if (manager == null) {
            logger.debug("Manager not found for setupId: {}", setupId);
            return null;
        }
        return manager.getHealthCheckManager();
    }

    @Override
    public dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot getSaturationSnapshotForSetup(String setupId) {
        PeeGeeQManager manager = activeManagers.get(setupId);
        if (manager == null) {
            logger.debug("Manager not found for setupId: {}", setupId);
            return null;
        }
        return manager.getSaturationSnapshot();
    }

    /**
     * Validates that all required database infrastructure exists in the schema.
     * This method connects directly to the database and checks for required tables.
     *
     * @param dbConfig The database configuration
     * @return Future that completes when validation is done
     */
    private Future<Void> validateDatabaseInfrastructure(DatabaseConfig dbConfig, TraceCtx traceCtx) {
        try (var scope = TraceContextUtil.mdcScope(traceCtx)) {
            logger.info("Validating database infrastructure for database={}, schema={}",
                    dbConfig.getDatabaseName(), dbConfig.getSchema());
        }

        return admin.withConnection(dbConfig, conn -> {
            // Ensure trace context is propagated to the validation connection block
            try (var scope = TraceContextUtil.mdcScope(traceCtx)) {
                // Check what tables exist in the schema
                String checkTablesSQL =
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = $1 ORDER BY table_name";

                return conn.preparedQuery(checkTablesSQL).execute(Tuple.of(dbConfig.getSchema()))
                        .compose(rowSet -> {
                            // Restore trace context for result processing callbacks
                            try (var innerScope = TraceContextUtil.mdcScope(traceCtx)) {
                                logger.info("========== DATABASE INFRASTRUCTURE VALIDATION ==========");
                                logger.info("Database: {}, Schema: {}", dbConfig.getDatabaseName(),
                                        dbConfig.getSchema());

                                Set<String> tables = new HashSet<>();
                                rowSet.forEach(row -> {
                                    String tableName = row.getString("table_name");
                                    tables.add(tableName);
                                    logger.info("  - {}", tableName);
                                });

                                // Derive the required table list from the base template manifest
                                // so this check stays in sync automatically when new tables are added.
                                List<String> requiredTables;
                                try {
                                    requiredTables = List.copyOf(templateProcessor.resolveRequiredTables("base"));
                                } catch (java.io.IOException e) {
                                    logger.error("Could not resolve required tables from base template manifest", e);
                                    return Future.<Void>failedFuture(e);
                                }

                                logger.info("========== REQUIRED TABLES CHECK ({} tables): {} ==========",
                                        requiredTables.size(), requiredTables);
                                List<String> missingTables = new ArrayList<>();
                                for (String required : requiredTables) {
                                    boolean exists = tables.contains(required);
                                    logger.info("  {}: {}", required, exists ? "✓ EXISTS" : "✗ MISSING");
                                    if (!exists) {
                                        missingTables.add(required);
                                    }
                                }

                                if (!missingTables.isEmpty()) {
                                    logger.error("VALIDATION FAILED: Missing required tables: {}", missingTables);
                                    // A schema provisioned before a table was added to the templates
                                    // is refused, not upgraded: connecting applies no DDL (S-5).
                                    return Future.<Void>failedFuture(new IllegalStateException(
                                            "Database infrastructure validation failed - missing tables: "
                                                    + missingTables + ". Connecting applies no DDL. Add the "
                                                    + "missing tables with the Flyway migrations in "
                                                    + "peegeeq-migrations, or with the base template scripts in "
                                                    + "db/templates/base, then connect again."));
                                }

                                logger.info("========== VALIDATION PASSED ==========");
                                return Future.<Void>succeededFuture();
                            }
                        });
            }
        });
    }

    @Override
    public dev.mars.peegeeq.api.QueueFactoryProvider getQueueFactoryProviderForSetup(String setupId) {
        PeeGeeQManager manager = activeManagers.get(setupId);
        if (manager == null) {
            logger.debug("Manager not found for setupId: {}", setupId);
            return null;
        }
        return manager.getQueueFactoryProvider();
    }

    /**
     * Closes this service and releases its owned resources.
     *
     * Teardown order:
     * 1. Close each active setup's manager (cancels timers, releases pools; drops no database)
     * 2. Close setup worker executor
     * 3. Close Vertx only if this service created it
     *
     * <p><b>Completion contract for a service-owned Vert.x.</b> When this service created its own
     * Vert.x, its close Future was created off-context with the service and is completed <i>before</i>
     * that Vert.x is closed. It therefore remains observable after the setup worker executor has been
     * terminated. The Future signals "this service's resources are released", not "the owned Vert.x
     * has finished closing".
     *
     * <p>This ordering is required, not stylistic. A caller reached by
     * {@code .eventually(() -> service.close())} from inside a request chain is running <i>on</i> the
     * very event loop being torn down. Closing that loop first leaves no thread able to deliver the
     * completion: the continuation is rejected and silently dropped, so the caller is never notified
     * and simply hangs. See {@code PeeGeeQDatabaseSetupServiceLifecycleTest}.
     */
    public Future<Void> close() {
        if (!closed.compareAndSet(false, true)) {
            return closeFuture;
        }

        // Close each active manager to cancel background timers and release pool connections.
        // destroySetup() is intentionally NOT called here: it is non-destructive (it drops no database),
        // but it also closes factories/event-stores and clears the in-memory maps — a fuller per-setup
        // teardown than a service close needs. Closing the managers is enough to release resources.
        // Capture the first manager-close failure while keeping each close's Future succeeded so the
        // composite completes and every manager is attempted; re-raise it below instead of erasing it (a
        // failed close usually means a leaked connection pool).
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        List<Future<Void>> closeFutures = new ArrayList<>(activeManagers.values()).stream()
                .map(manager -> manager.closeReactive()
                        .onFailure(error -> {
                            logger.error("Failed to close manager during service close: {}", error.getMessage(), error);
                            firstError.compareAndSet(null, error);
                        }))
                .toList();

        Future.join(closeFutures)
                .transform(ar -> Future.<Void>succeededFuture())
                .compose(v -> setupWorkerExecutor.close())
                .transform(executorAr -> {
                    if (executorAr.failed()) {
                        firstError.compareAndSet(null, executorAr.cause());
                    }
                    // Surface any captured failure BEFORE closing this service's own Vert.x — a continuation
                    // chained AFTER vertx.close() would be dispatched to the closed event loop and dropped.
                    Throwable err = firstError.get();
                    return err != null ? Future.<Void>failedFuture(err) : Future.<Void>succeededFuture();
                })
                .onSuccess(v -> finishClose(null))
                .onFailure(this::finishClose);

        return closeFuture;
    }

    /**
     * Final teardown step: settles the construction-bound public close Future, then closes the Vert.x
     * this service created — in that order.
     *
     * <p>For a service-owned Vert.x the public promise is context-free, so an already-registered
     * continuation is delivered without dispatching back to the setup worker being terminated. Only
     * then is {@code vertx.close()} queued with {@code runOnContext}. Reversing the two strands the
     * caller on a dead loop (see the close() javadoc).
     *
     * <p>The close is observed rather than ignored: a failure is logged. It is not chained into the
     * returned Future, because by then the caller has already been given the outcome.
     */
    private void finishClose(Throwable failure) {
        if (failure == null) {
            closePromise.complete();
        } else {
            closePromise.fail(failure);
        }

        if (ownsVertx) {
            try {
                vertx.runOnContext(v -> vertx.close()
                        .onFailure(e -> logger.warn("Error closing service-owned Vert.x: {}", e.getMessage())));
            } catch (RuntimeException error) {
                logger.warn("Could not schedule service-owned Vert.x close: {}", error.getMessage(), error);
            }
        }
    }
}
