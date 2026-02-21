# Core Concepts

A deep-dive into the architectural patterns and technologies used in this project.

---

## 1. Microservices Architecture

### What it is
An application style where a system is decomposed into small, independently deployable services. Each service:
- Owns its own database (Database-per-Service pattern)
- Communicates via well-defined APIs (HTTP) or messaging (Kafka)
- Can be scaled, deployed, and failed independently

### In this project
| Service | Responsibility | Own DB |
|---|---|---|
| order-service | Accepts and persists orders | `order_db` |
| inventory-service | Manages stock levels | `inventory_db` |
| payment-service | Processes payments asynchronously | `payment_db` |
| notification-service | Sends email/SMS | (stateless) |
| api-gateway | Single entry point, routing, CORS, retry | — |

### Trade-offs
| Pro | Con |
|---|---|
| Independent deployment | Network latency between services |
| Technology freedom per service | Distributed transactions are complex |
| Fault isolation | More operational overhead |
| Team autonomy | Data consistency requires eventual consistency patterns |

---

## 2. API Gateway Pattern

### What it is
A single entry point for all clients. The gateway handles:
- **Routing**: forwards requests to the correct service based on path
- **Cross-cutting concerns**: CORS, retry, rate limiting, auth (if added)
- **Protocol translation**: can aggregate multiple service calls

### In this project
Spring Cloud Gateway (reactive, Netty-based) routes by URL prefix:
```yaml
routes:
  - id: order-service
    uri: http://localhost:8081
    predicates:
      - Path=/api/orders/**
    filters:
      - name: Retry
        args: { retries: 3, statuses: BAD_GATEWAY }
```

### Critical pitfall
**Never** add `spring-boot-starter-web` to the gateway module. Spring Cloud Gateway runs on **Netty** (non-blocking). The servlet web starter conflicts and causes a startup crash.

---

## 3. Synchronous Communication: Feign + Resilience4j

### OpenFeign
A declarative HTTP client. Instead of writing `RestTemplate` boilerplate, you declare an interface:

```java
@FeignClient(name = "inventory-service", url = "${services.inventory.url}")
public interface InventoryFeignClient {
    @GetMapping("/api/inventory/check")
    InventoryResponse checkStock(@RequestParam String skuCode, @RequestParam Integer quantity);
}
```

Spring generates the implementation at startup. Feign handles serialization, error decoding, and logging.

### Resilience4j Circuit Breaker

A circuit breaker protects a service from cascading failures:

```
CLOSED ──(failure threshold exceeded)──► OPEN ──(wait duration)──► HALF-OPEN
  ▲                                                                      │
  └──────────────────(probe succeeds)────────────────────────────────────┘
```

| State | Behavior |
|---|---|
| **CLOSED** | Requests flow normally; failures are counted |
| **OPEN** | Requests immediately call the fallback; no calls to downstream |
| **HALF-OPEN** | Allows a limited number of probe calls to test recovery |

Configuration in `application.yml`:
```yaml
resilience4j:
  circuitbreaker:
    instances:
      inventoryService:
        failure-rate-threshold: 50          # open when 50% of calls fail
        sliding-window-size: 10             # over last 10 calls
        wait-duration-in-open-state: 10s    # stay open for 10s before probing
```

Applied in code via annotation:
```java
@CircuitBreaker(name = "inventoryService", fallbackMethod = "inventoryFallback")
public OrderResponse placeOrder(OrderRequest request) { ... }

public OrderResponse inventoryFallback(OrderRequest request, Throwable t) {
    throw new InsufficientStockException("Inventory unavailable: " + request.getSkuCode());
}
```

> **Why `@CircuitBreaker` instead of Feign `fallback=`?**
> In Spring Cloud 2024 + `@EnableCaching`, the `FeignCachingInvocationHandlerFactory` wraps Feign
> invocations and prevents the Feign-native fallback from firing. Using `@CircuitBreaker` on the
> service method is the explicit, reliable alternative.

---

## 4. Asynchronous Communication: Apache Kafka

### Why async?
- **Decoupling**: order-service doesn't need to know if payment-service is running
- **Resilience**: if payment-service is down, the message waits in Kafka
- **Throughput**: publisher doesn't block waiting for consumers

### Flow in this project
```
order-service ──publishes──► ORDER_PLACED topic ──consumed by──► payment-service
                                                 └──consumed by──► notification-service
```

Two independent consumer groups mean each service gets every message.

### Producer (order-service)
```java
kafkaTemplate.send("ORDER_PLACED", OrderPlacedEvent.builder()
    .orderId(saved.getId())
    .skuCode(saved.getSkuCode())
    .customerEmail(saved.getCustomerEmail())
    .build());
```

### Consumer (payment-service)
```java
@RetryableTopic(attempts = "4", autoCreateTopics = "true")
@KafkaListener(topics = "ORDER_PLACED", groupId = "payment-consumer-group")
public void handleOrderPlaced(OrderPlacedEvent event) {
    paymentService.processPayment(event);
}

@DltHandler
public void handleDlt(OrderPlacedEvent event, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
    // Dead-letter: alert ops, persist failure
}
```

### @RetryableTopic (Dead Letter Topic)
When a consumer throws an exception, `@RetryableTopic(attempts="4")` creates:
- `ORDER_PLACED-retry-0`, `ORDER_PLACED-retry-1`, `ORDER_PLACED-retry-2` (3 retry topics)
- `ORDER_PLACED-dlt` (dead-letter topic after all retries exhausted)
- `@DltHandler` method is called for DLT messages

### Trusted packages (critical)
Kafka `JsonDeserializer` requires you to whitelist the packages of classes it can deserialize. Without this, you get `ClassNotFoundException`:
```yaml
spring.kafka.consumer.properties:
  spring.json.trusted.packages: "com.ecommerce.paymentservice.event"
  spring.json.type.mapping: "orderPlacedEvent:com.ecommerce.paymentservice.event.OrderPlacedEvent"
```

---

## 5. Redis Caching

### Why cache?
`GET /api/inventory/check` is called on every order placement. With high throughput, this would hammer the database. Redis stores the result in memory for subsequent identical requests.

### Spring Cache abstraction
```java
@Cacheable(value = "inventory", key = "#skuCode + '-' + #quantity")
public InventoryResponse checkStock(String skuCode, Integer quantity) {
    // Only runs on cache MISS; result is stored in Redis
    return inventoryRepository.findBySkuCode(skuCode)...
}
```

### Serializer choice matters
Default Spring Redis serialization uses Java's `ObjectOutputStream`, which requires the cached class to implement `Serializable`. A better approach is JSON serialization:

```java
@Bean
public RedisCacheManager cacheManager(RedisConnectionFactory factory) {
    RedisCacheConfiguration config = RedisCacheConfiguration.defaultCacheConfig()
        .entryTtl(Duration.ofMinutes(10))
        .serializeValuesWith(SerializationPair.fromSerializer(
            new GenericJackson2JsonRedisSerializer()));  // ← JSON, not JDK
    return RedisCacheManager.builder(factory).cacheDefaults(config).build();
}
```

---

## 6. Optimistic Locking

### The problem
Two concurrent requests both try to reduce `SKU-PHONE-002` stock from 5:
- Thread A reads qty=5, computes 5-3=2
- Thread B reads qty=5, computes 5-3=2
- Thread A writes qty=2 ✓
- Thread B writes qty=2 ✗ (should have read qty=2, not 5!)

### @Version solution
JPA adds a version column to the table. Every update increments it. If the version you read doesn't match what's in the DB, the update is rejected:

```java
@Entity
public class Inventory {
    @Version
    private Long version;   // JPA manages this automatically
    ...
}
```

When Thread B tries to write:
- It read `version=0`, but the DB now has `version=1` (set by Thread A)
- JPA throws `ObjectOptimisticLockingFailureException`

### @Retryable handles it
```java
@Retryable(retryFor = ObjectOptimisticLockingFailureException.class, maxAttempts = 3)
@Transactional
public void reduceStock(String skuCode, Integer quantity) {
    // Re-reads fresh data on each retry
}
```

Thread B retries, reads `version=1, qty=2`, validates 2 >= 3 is false → throws `OutOfStockException` (correct behavior).

---

## 7. Virtual Threads (Java 21)

### Traditional threads
Each incoming HTTP request occupies one OS thread. Under high load (e.g. 10,000 concurrent requests), you need 10,000 OS threads — expensive in memory (~1MB stack each).

### Virtual threads (Project Loom)
Lightweight threads managed by the JVM. Millions can exist simultaneously because they don't map 1:1 to OS threads. When a virtual thread blocks on I/O (DB query, HTTP call), it yields the OS thread to another virtual thread.

### Enabling in Spring Boot 3.2+
```yaml
spring:
  threads:
    virtual:
      enabled: true
```

This one line makes Tomcat serve each request on a virtual thread instead of a platform thread — dramatically improving throughput for I/O-heavy services.

---

## 8. Distributed Tracing: Micrometer + Zipkin

### The problem
A single user request touches 3+ services. When something fails, which service caused it? Without tracing, you'd grep through 5 separate log files.

### How it works
1. API Gateway assigns a **Trace ID** when a request arrives
2. Every downstream service propagates the same Trace ID via HTTP headers
3. Each service adds its own **Span ID** (a unit of work within the trace)
4. All spans are sent to Zipkin asynchronously

### Log format
```
INFO [order-service, a3bc44718b825f69, 28359cae5ffcffcc] Received order request...
              │service name │ trace id (shared) │ span id (unique per service)
```

### Configuration
```yaml
management:
  zipkin:
    tracing:
      endpoint: http://localhost:9411/api/v2/spans  # Boot 3.x property (NOT spring.zipkin.base-url!)
  tracing:
    sampling:
      probability: 1.0   # 100% sampling for dev; use 0.1 in production
```

---

## 9. Database-per-Service Pattern

### Rule
Each microservice has its **own private database**. No service can directly query another service's DB.

| Service | DB | Port |
|---|---|---|
| order-service | order_db | 5435 |
| inventory-service | inventory_db | 5433 |
| payment-service | payment_db | 5434 |

### Why?
- **Loose coupling**: inventory-service can switch from PostgreSQL to MongoDB without affecting others
- **Independent scaling**: scale payment_db separately
- **Failure isolation**: order_db going down doesn't affect inventory queries

### Consequence: no JOIN queries across services
Need data from another service? Call its API or subscribe to its events. This project uses Kafka events to propagate order data to payment-service.

---

## 10. CompletableFuture for Parallel Async Tasks

### The problem
Sending email AND SMS sequentially wastes time:
```
email (200ms) → SMS (150ms) = 350ms total
```

### Parallel solution
```java
public void sendNotifications(OrderPlacedEvent event) {
    CompletableFuture<Void> emailFuture = sendEmailAsync(event);  // starts immediately
    CompletableFuture<Void> smsFuture  = sendSmsAsync(event);    // starts immediately

    CompletableFuture.allOf(emailFuture, smsFuture).join();  // wait for BOTH
    // Total time ≈ max(200ms, 150ms) = 200ms
}

@Async("taskExecutor")  // runs on thread pool, not the Kafka listener thread
public CompletableFuture<Void> sendEmailAsync(OrderPlacedEvent event) { ... }
```

The `@Async` annotation requires `@EnableAsync` and a configured `Executor` bean (`AsyncConfig`).

---

## 11. Spring Data JPA & Hibernate DDL

### ddl-auto: update
In all `application.yml` files:
```yaml
spring.jpa.hibernate.ddl-auto: update
```

On startup, Hibernate compares entity definitions against the existing DB schema and adds missing columns/tables. Never use `create-drop` in production (destroys data on restart).

### Entity lifecycle callbacks
```java
@PrePersist
protected void onCreate() {
    createdAt = LocalDateTime.now();
}
```

These run automatically before INSERT / UPDATE — no need for manual timestamp management.

---

## 12. Maven Multi-Module Build

### Structure
```
parent pom.xml          ← manages versions, shared deps, plugin config
├── order-service/
│   └── pom.xml         ← inherits parent, adds service-specific deps
├── inventory-service/
...
```

### Why multi-module?
- Single `mvn clean install` builds all services
- Version consistency: `spring-cloud.version` declared once in parent
- Shared test config in one place
- Reactor build order: Maven resolves inter-module dependencies

### Build individual module
```bash
mvn package -pl inventory-service -DskipTests    # build only inventory
mvn package -pl order-service,inventory-service  # build two modules
```

### annotationProcessorPaths (Lombok fix)
Java 17+ requires Lombok to be explicitly listed as an annotation processor:
```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
        <annotationProcessorPaths>
            <path>
                <groupId>org.projectlombok</groupId>
                <artifactId>lombok</artifactId>
            </path>
        </annotationProcessorPaths>
    </configuration>
</plugin>
```
Without this, `@Data`, `@Builder`, `@Slf4j` annotations are silently ignored and the build fails with `cannot find symbol: method getXxx()`.
