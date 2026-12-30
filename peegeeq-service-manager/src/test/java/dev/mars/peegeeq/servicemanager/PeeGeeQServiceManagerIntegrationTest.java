package dev.mars.peegeeq.servicemanager;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import io.vertx.core.Vertx;
import io.vertx.core.DeploymentOptions;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.consul.ConsulContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for PeeGeeQServiceManager using real Consul via Testcontainers.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-24
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
class PeeGeeQServiceManagerIntegrationTest {
    
    private static final Logger logger = LoggerFactory.getLogger(PeeGeeQServiceManagerIntegrationTest.class);
    private static final int TEST_PORT = 9090;
    
    @Container
    static ConsulContainer consul = new ConsulContainer(TestContainerImages.CONSUL_IMAGE);
    
    private PeeGeeQServiceManager serviceManager;
    private WebClient webClient;
    
    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext testContext) {
        // The Consul address is passed to the constructor; PeeGeeQ reads no system properties.
        serviceManager = new PeeGeeQServiceManager(TEST_PORT, consul.getHost(), consul.getFirstMappedPort());

        vertx.deployVerticle(serviceManager, new DeploymentOptions()
                .setConfig(new JsonObject().put("request.timeout", 400).put("service.name", "manager-test")))
            .onSuccess(deploymentId -> {
                logger.info("Service Manager deployed successfully");

                // Create web client for testing
                webClient = WebClient.create(vertx);
                testContext.completeNow();
            })
            .onFailure(throwable -> {
                logger.error("Failed to deploy Service Manager", throwable);
                testContext.failNow(throwable);
            });
    }
    
    @AfterEach
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        if (webClient != null) {
            webClient.close();
        }
        
        if (serviceManager != null) {
            vertx.undeploy(serviceManager.deploymentID())
                .onSuccess(v -> {
                    logger.info("Service Manager undeployed successfully");
                    testContext.completeNow();
                })
                .onFailure(throwable -> {
                    logger.error("Failed to undeploy Service Manager", throwable);
                    testContext.failNow(throwable);
                });
        } else {
            testContext.completeNow();
        }
    }
    
    @Test
    void testHealthEndpoint(Vertx vertx, VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/health")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject health = response.bodyAsJsonObject();
                    assertNotNull(health);
                    assertEquals("UP", health.getString("status"));
                    assertEquals("manager-test", health.getString("service"));
                    assertEquals("registered", health.getString("consul"),
                            "the service manager registered with the real Consul: " + health.encode());
                    assertTrue(health.containsKey("timestamp"));

                    logger.info("Health endpoint test passed: {}", health.encode());
                    testContext.completeNow();
                })));
    }
    
    @Test
    void testInstanceRegistration(Vertx vertx, VertxTestContext testContext) {
        JsonObject registrationData = new JsonObject()
                .put("instanceId", "test-instance-integration-01")
                .put("host", "localhost")
                .put("port", 8080)
                .put("version", "1.0.0")
                .put("environment", "test")
                .put("region", "local")
                .put("metadata", new JsonObject()
                        .put("datacenter", "test-dc")
                        .put("cluster", "test-cluster"));
        
        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(registrationData)
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    if (response.statusCode() != 201) {
                        logger.error("Registration failed with status {}: {}", response.statusCode(), response.bodyAsString());
                    }
                    assertEquals(201, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertEquals("Instance registered successfully", result.getString("message"));
                    assertEquals("test-instance-integration-01", result.getString("instanceId"));

                    logger.info("Instance registration test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }

    @Test
    void testInvalidInstanceRegistration(Vertx vertx, VertxTestContext testContext) {
        JsonObject invalidData = new JsonObject()
                .put("instanceId", "")
                .put("host", "localhost")
                .put("port", 8080);

        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(invalidData)
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(400, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertEquals("instanceId is required", result.getString("error"));

                    logger.info("Invalid registration test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }
    
    @Test
    void testInstanceDiscovery(Vertx vertx, VertxTestContext testContext) {
        // First register an instance
        JsonObject registrationData = new JsonObject()
                .put("instanceId", "test-instance-discovery-01")
                .put("host", "localhost")
                .put("port", 8081)
                .put("version", "1.0.0")
                .put("environment", "test")
                .put("region", "local");
        
        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(registrationData)
                .compose(registerResponse -> {
                    assertEquals(201, registerResponse.statusCode());
                    
                    // Now discover instances
                    return webClient.get(TEST_PORT, "localhost", "/api/v1/instances")
                            .send();
                })
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());
                    
                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertTrue(result.containsKey("instances"));
                    assertTrue(result.getJsonArray("instances").size() > 0);
                    
                    logger.info("Instance discovery test passed: found {} instances", 
                            result.getJsonArray("instances").size());
                    testContext.completeNow();
                })));
    }
    
    @Test
    void testInstanceUnregistration(Vertx vertx, VertxTestContext testContext) {
        String instanceId = "test-instance-unregister-01";
        
        // First register an instance
        JsonObject registrationData = new JsonObject()
                .put("instanceId", instanceId)
                .put("host", "localhost")
                .put("port", 8082)
                .put("version", "1.0.0")
                .put("environment", "test")
                .put("region", "local");
        
        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(registrationData)
                .compose(registerResponse -> {
                    assertEquals(201, registerResponse.statusCode());
                    
                    // Now unregister the instance
                    return webClient.delete(TEST_PORT, "localhost", "/api/v1/instances/" + instanceId + "/deregister")
                            .send();
                })
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());
                    
                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertEquals("Instance unregistered successfully", result.getString("message"));
                    assertEquals(instanceId, result.getString("instanceId"));
                    
                    logger.info("Instance unregistration test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }

    @Test
    void testInstanceHealthCheck(Vertx vertx, VertxTestContext testContext) {
        String instanceId = "test-instance-health-01";
        JsonObject registrationData = new JsonObject()
                .put("instanceId", instanceId)
                .put("host", "localhost")
                .put("port", 8091)
                .put("version", "1.0.0")
                .put("environment", "test");

        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(registrationData)
                .compose(registerResponse -> {
                    assertEquals(201, registerResponse.statusCode());
                    return webClient.get(TEST_PORT, "localhost", "/api/v1/instances/" + instanceId + "/health").send();
                })
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertEquals(instanceId, result.getString("instanceId"));
                    assertTrue(result.containsKey("status"));
                    assertTrue(result.containsKey("healthy"));
                    assertTrue(result.containsKey("timestamp"));

                    logger.info("Instance health test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }

    @Test
    void testListInstancesWithFilters(Vertx vertx, VertxTestContext testContext) {
        JsonObject eastInstance = new JsonObject()
                .put("instanceId", "test-filter-east-01")
                .put("host", "localhost")
                .put("port", 8092)
                .put("environment", "test")
                .put("region", "us-east-1");

        JsonObject westInstance = new JsonObject()
                .put("instanceId", "test-filter-west-01")
                .put("host", "localhost")
                .put("port", 8093)
                .put("environment", "test")
                .put("region", "us-west-1");

        webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(eastInstance)
                .compose(eastResponse -> {
                    assertEquals(201, eastResponse.statusCode());
                    return webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                            .putHeader("Content-Type", "application/json")
                            .sendJsonObject(westInstance);
                })
                .compose(westResponse -> {
                    assertEquals(201, westResponse.statusCode());
                    return webClient.get(TEST_PORT, "localhost", "/api/v1/instances?environment=test&region=us-east-1").send();
                })
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertEquals("test", result.getString("filteredByEnvironment"));
                    assertEquals("us-east-1", result.getString("filteredByRegion"));
                    assertEquals(1, result.getInteger("instanceCount"));

                    JsonArray instances = result.getJsonArray("instances");
                    assertNotNull(instances);
                    assertEquals(1, instances.size());
                    JsonObject instance = instances.getJsonObject(0);
                    assertEquals("test-filter-east-01", instance.getString("instanceId"));
                    assertEquals("test", instance.getString("environment"));
                    assertEquals("us-east-1", instance.getString("region"));

                    logger.info("Filtered instance discovery test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }
    
    @Test
    void federationBoundsUnresponsiveBackend(Vertx vertx, VertxTestContext testContext) {
        var upstream = vertx.createHttpServer();
        var received = new java.util.concurrent.atomic.AtomicBoolean();
        String id = "slow-federation";
        upstream.requestHandler(request -> received.set(request.path().equals("/api/v1/management/metrics")))
                .listen(0, "127.0.0.1")
                .compose(server -> webClient.post(TEST_PORT, "localhost", "/api/v1/instances/register")
                        .sendJsonObject(new JsonObject().put("instanceId", id).put("host", "127.0.0.1")
                                .put("port", server.actualPort()).put("version", "1.0.0").put("environment", "test")))
                .compose(response -> {
                    assertEquals(201, response.statusCode(), response.bodyAsString());
                    return webClient.get(TEST_PORT, "localhost", "/api/v1/federated/metrics").timeout(4000).send();
                })
                .map(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    assertTrue(received.get());
                    var instances = response.bodyAsJsonObject().getJsonObject("metrics").getJsonArray("instances");
                    var result = instances.stream().map(JsonObject.class::cast)
                            .filter(item -> id.equals(item.getString("instanceId"))).findFirst().orElseThrow();
                    assertTrue(result.getBoolean("error", false), result.encode());
                    assertTrue(result.getString("message").contains("400"), result.encode());
                    return response;
                })
                .transform(TestCleanup.cleanup(() -> webClient.delete(TEST_PORT, "localhost",
                        "/api/v1/instances/" + id + "/deregister").send().map(response -> {
                    assertEquals(200, response.statusCode());
                    return null;
                })))
                .transform(TestCleanup.cleanup(upstream::close))
                .onComplete(testContext.succeeding(v -> testContext.completeNow()));
    }

    @Test
    void testFederatedOverview(Vertx vertx, VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/api/v1/federated/overview")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertTrue(result.containsKey("message"));
                    assertTrue(result.containsKey("instanceCount"));
                    assertTrue(result.containsKey("timestamp"));

                    logger.info("Federated overview test passed: {}", result.encode());
                    testContext.completeNow();
                })));
    }
    
    @Test
    void testFederatedQueues(Vertx vertx, VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/api/v1/federated/queues")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertTrue(result.containsKey("message"));
                    assertTrue(result.containsKey("instanceCount"));
                    assertTrue(result.containsKey("queueCount"));
                    assertTrue(result.containsKey("queues"));

                    logger.info("Federated queues test passed: found {} queues across {} instances",
                            result.getInteger("queueCount"), result.getInteger("instanceCount"));
                    testContext.completeNow();
                })));
    }
    
    @Test
    void testFederatedConsumerGroups(Vertx vertx, VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/api/v1/federated/consumer-groups")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());

                    JsonObject result = response.bodyAsJsonObject();
                    assertNotNull(result);
                    assertTrue(result.containsKey("message"));
                    assertTrue(result.containsKey("instanceCount"));
                    assertTrue(result.containsKey("groupCount"));
                    assertTrue(result.containsKey("consumerGroups"));

                    logger.info("Federated consumer groups test passed: found {} groups across {} instances",
                            result.getInteger("groupCount"), result.getInteger("instanceCount"));
                    testContext.completeNow();
                })));
    }
}
