package dev.mars.peegeeq.servicemanager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.servicemanager.config.ServiceManagerConfig;
import dev.mars.peegeeq.servicemanager.discovery.ConsulServiceDiscovery;
import dev.mars.peegeeq.servicemanager.federation.FederatedManagementHandler;
import dev.mars.peegeeq.servicemanager.registration.InstanceRegistrationHandler;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.consul.ConsulClient;
import io.vertx.ext.consul.ConsulClientOptions;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.CorsHandler;
import io.vertx.ext.web.handler.StaticHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PeeGeeQ Service Manager - Discovery and Federation Service
 * 
 * This service acts as a central discovery and federation point for multiple PeeGeeQ instances.
 * It provides:
 * - Service discovery using Consul
 * - Instance registration and health monitoring
 * - Federated management API that routes requests to registered instances
 * - Load balancing and failover capabilities
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-24
 * @version 1.0
 */
public class PeeGeeQServiceManager extends AbstractVerticle {
    
    private static final Logger logger = LoggerFactory.getLogger(PeeGeeQServiceManager.class);
    
    private final JsonObject overrides = new JsonObject();
    private ServiceManagerConfig settings;
    private HttpServer server;
    private ConsulClient consulClient;
    private ConsulServiceDiscovery serviceDiscovery;
    private ObjectMapper objectMapper;
    // True only after Consul accepted this service manager's registration.
    private volatile boolean consulRegistered;

    public PeeGeeQServiceManager() {
    }

    public PeeGeeQServiceManager(int port) {
        overrides.put("service.port", port);
    }

    public PeeGeeQServiceManager(int port, String consulHost, int consulPort) {
        this(port);
        overrides.put("consul.host", consulHost).put("consul.port", consulPort);
    }

    @Override
    public void start(Promise<Void> startPromise) {
        settings = new ServiceManagerConfig(config().copy().mergeIn(overrides));
        int port = settings.getServicePort();
        // Initialize Tracing for start-up
        Context ctx = vertx.getOrCreateContext();
        if (ctx.get(TraceContextUtil.CONTEXT_TRACE_KEY) == null) {
            TraceCtx trace = TraceCtx.createNew();
            ctx.put(TraceContextUtil.CONTEXT_TRACE_KEY, trace);
            try (var scope = TraceContextUtil.mdcScope(trace)) {
                logger.info("Starting PeeGeeQ Service Manager on port {} with Trace ID: {}", port, trace.traceId());
            }
        } else {
            logger.info("Starting PeeGeeQ Service Manager on port {}", port);
        }
        
        // Initialize components
        initializeComponents();
        
        // Create and configure router
        Router router = createRouter();
        
        // Start HTTP server with composable Future chain
        vertx.createHttpServer()
                .requestHandler(router)
                .listen(port)
                .compose(httpServer -> {
                    server = httpServer;
                    logger.info("PeeGeeQ Service Manager started successfully on port {}", port);

                    // Register this service manager with Consul (optional). The success line is
                    // logged only after Consul accepted the registration.
                    return registerSelfWithConsul()
                        .onSuccess(v -> {
                            consulRegistered = true;
                            logger.info("Service Manager registered with Consul at {}:{}", settings.getConsulHost(), settings.getConsulPort());
                        })
                        .onFailure(throwable ->
                            logger.warn("Failed to register with Consul at {}:{} (continuing without Consul): {}",
                                    settings.getConsulHost(), settings.getConsulPort(), throwable.getMessage()))
                        .transform(ar -> Future.<Void>succeededFuture());
                })
                .onSuccess(v -> startPromise.complete())
                .onFailure(cause -> {
                    logger.error("Failed to start PeeGeeQ Service Manager", cause);
                    startPromise.fail(cause);
                });
    }
    
    @Override
    public void stop(Promise<Void> stopPromise) {
        logger.info("Stopping PeeGeeQ Service Manager...");
        
        if (server != null) {
            server.close()
                .onSuccess(v -> {
                    logger.info("PeeGeeQ Service Manager stopped successfully");
                    stopPromise.complete();
                })
                .onFailure(cause -> {
                    logger.error("Error stopping PeeGeeQ Service Manager", cause);
                    stopPromise.fail(cause);
                });
        } else {
            stopPromise.complete();
        }
    }
    
    private void initializeComponents() {
        // Initialize Jackson ObjectMapper
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        
        // Initialize Consul client
        ConsulClientOptions consulOptions = new ConsulClientOptions()
                .setHost(settings.getConsulHost())
                .setPort(settings.getConsulPort());
        
        consulClient = ConsulClient.create(vertx, consulOptions);
        
        // Initialize service discovery
        serviceDiscovery = new ConsulServiceDiscovery(vertx, consulClient, objectMapper, settings);
        
        logger.info("Initialized components - Consul: {}:{}", settings.getConsulHost(), settings.getConsulPort());
    }
    
    private Router createRouter() {
        Router router = Router.router(vertx);
        
        // Add CORS handler - using Vert.x 5.x API (matching working pattern from peegeeq-rest)
        router.route().handler(CorsHandler.create()
                .allowedMethod(io.vertx.core.http.HttpMethod.GET)
                .allowedMethod(io.vertx.core.http.HttpMethod.POST)
                .allowedMethod(io.vertx.core.http.HttpMethod.PUT)
                .allowedMethod(io.vertx.core.http.HttpMethod.DELETE)
                .allowedMethod(io.vertx.core.http.HttpMethod.OPTIONS)
                .allowedHeader("Content-Type")
                .allowedHeader("Authorization"));
        
        // Add body handler
        router.route().handler(BodyHandler.create());
        
        // Add W3C trace context handler - extracts traceparent and sets up trace context
        router.route().handler(routingCtx -> {
            String traceparent = routingCtx.request().getHeader("traceparent");
            TraceCtx traceCtx = TraceContextUtil.parseOrCreate(traceparent);
            
            // Store in Vert.x Context (source of truth)
            Context vertxCtx = Vertx.currentContext();
            if (vertxCtx != null) {
                vertxCtx.put(TraceContextUtil.CONTEXT_TRACE_KEY, traceCtx);
            }
            
            // Set MDC for logging during this request
            TraceContextUtil.setMDCFromTraceparent(traceCtx.traceparent());
            
            // Continue to next handler, cleanup MDC when response ends
            routingCtx.response().endHandler(v -> TraceContextUtil.clearTraceMDC());
            routingCtx.next();
        });
        
        // Create handlers
        InstanceRegistrationHandler registrationHandler = new InstanceRegistrationHandler(serviceDiscovery, objectMapper);
        FederatedManagementHandler federatedHandler = new FederatedManagementHandler(serviceDiscovery, objectMapper, settings);
        
        // Health check endpoint
        router.get("/health").handler(ctx -> {
            JsonObject health = new JsonObject()
                    .put("status", "UP")
                    .put("service", settings.getServiceName())
                    .put("timestamp", System.currentTimeMillis())
                    .put("consul", consulRegistered ? "registered" : "not-registered");
            
            ctx.response()
                    .setStatusCode(200)
                    .putHeader("content-type", "application/json")
                    .end(health.encode()).onFailure(error -> logger.warn("Failed to send health response", error));
        });
        
        // Instance registration endpoints
        router.post("/api/v1/instances/register").handler(registrationHandler::registerInstance);
        router.delete("/api/v1/instances/:instanceId/deregister").handler(registrationHandler::deregisterInstance);
        router.get("/api/v1/instances").handler(registrationHandler::listInstances);
        router.get("/api/v1/instances/:instanceId/health").handler(registrationHandler::checkInstanceHealth);
        
        // Federated management endpoints
        router.get("/api/v1/federated/overview").handler(federatedHandler::getFederatedOverview);
        router.get("/api/v1/federated/queues").handler(federatedHandler::getFederatedQueues);
        router.get("/api/v1/federated/consumer-groups").handler(federatedHandler::getFederatedConsumerGroups);
        router.get("/api/v1/federated/event-stores").handler(federatedHandler::getFederatedEventStores);
        router.get("/api/v1/federated/metrics").handler(federatedHandler::getFederatedMetrics);
        
        // Instance-specific routing endpoints
        router.get("/api/v1/instances/:instanceId/overview").handler(federatedHandler::getInstanceOverview);
        router.get("/api/v1/instances/:instanceId/queues").handler(federatedHandler::getInstanceQueues);
        router.get("/api/v1/instances/:instanceId/consumer-groups").handler(federatedHandler::getInstanceConsumerGroups);
        router.get("/api/v1/instances/:instanceId/event-stores").handler(federatedHandler::getInstanceEventStores);
        router.get("/api/v1/instances/:instanceId/metrics").handler(federatedHandler::getInstanceMetrics);
        
        // Static file serving for management UI (if needed)
        router.route("/ui/*").handler(StaticHandler.create("webroot").setIndexPage("index.html"));
        router.route("/").handler(ctx -> ctx.response().putHeader("location", "/ui/").setStatusCode(302).end().onFailure(error -> logger.warn("Failed to redirect", error)));
        
        logger.info("Router configured with registration and federation endpoints");
        return router;
    }
    
    private Future<Void> registerSelfWithConsul() {
        Promise<Void> promise = Promise.promise();

        // Register this service manager instance with Consul
        io.vertx.ext.consul.ServiceOptions serviceOptions = new io.vertx.ext.consul.ServiceOptions()
                .setId(settings.getServiceName() + "-" + System.currentTimeMillis())
                .setName(settings.getServiceName())
                .setAddress("localhost")
                .setPort(server.actualPort());

        // Add health check (use interval for HTTP checks, not TTL)
        io.vertx.ext.consul.CheckOptions healthCheck = new io.vertx.ext.consul.CheckOptions()
                .setHttp("http://localhost:" + server.actualPort() + "/health")
                .setInterval("10s");

        serviceOptions.setCheckOptions(healthCheck);

        consulClient.registerService(serviceOptions)
            .onSuccess(v -> promise.complete())
            .onFailure(cause -> promise.fail(cause));

        return promise.future();
    }
    
    public static void main(String[] args) {
        var defaults = new ServiceManagerConfig();
        int port = args.length > 0 ? Integer.parseInt(args[0]) : defaults.getServicePort();
        String consulHost = args.length > 1 ? args[1] : defaults.getConsulHost();
        int consulPort = args.length > 2 ? Integer.parseInt(args[2]) : defaults.getConsulPort();

        // Display PeeGeeQ logo
        System.out.println();
        System.out.println("    ____            ______            ____");
        System.out.println("   / __ \\___  ___  / ____/__  ___    / __ \\");
        System.out.println("  / /_/ / _ \\/ _ \\/ / __/ _ \\/ _ \\  / / / /");
        System.out.println(" / ____/  __/  __/ /_/ /  __/  __/ / /_/ /");
        System.out.println("/_/    \\___/\\___/\\____/\\___/\\___/  \\___\\_\\");
        System.out.println();
        System.out.println("PostgreSQL Event-Driven Queue System");
        System.out.println("Service Manager - Vert.x " + Vertx.class.getPackage().getImplementationVersion());
        System.out.println();

        Vertx vertx = Vertx.vertx();

        // Deploy Service Manager with composable Future chain
        Future.succeededFuture(vertx)
            .compose(v -> vertx.deployVerticle(new PeeGeeQServiceManager(port, consulHost, consulPort)))
            .compose(deploymentId -> {
                logger.info("PeeGeeQ Service Manager deployed successfully with ID: {}", deploymentId);
                return Future.succeededFuture();
            })
            .onFailure(cause -> {
                logger.error("Failed to deploy PeeGeeQ Service Manager", cause);
                System.exit(1);
            });
    }
}
