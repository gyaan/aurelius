# Testing Guide

All tests are run against the API Gateway (`http://localhost:8080`).
Make sure all 5 services and Docker infrastructure are running before executing tests.

---

## Prerequisites

```bash
# Verify all services are healthy
curl http://localhost:8080/actuator/health   # {"status":"UP"}
curl http://localhost:8081/actuator/health
curl http://localhost:8082/actuator/health
curl http://localhost:8083/actuator/health
curl http://localhost:8084/actuator/health

# Seed test inventory (run once)
docker exec inventory-db psql -U postgres -d inventory_db -c "
  INSERT INTO inventory (sku_code, quantity, version)
  VALUES ('SKU-LAPTOP-001', 50, 0),
         ('SKU-PHONE-002',   5, 0),
         ('SKU-EMPTY-003',   0, 0)
  ON CONFLICT (sku_code) DO NOTHING;
"
```

---

## Test 1 — Health checks for all services

```bash
for port in 8080 8081 8082 8083 8084; do
  echo -n "localhost:$port  →  "
  curl -s http://localhost:$port/actuator/health
  echo
done
```

**Expected:**
```
localhost:8080  →  {"status":"UP"}
localhost:8081  →  {"status":"UP"}
localhost:8082  →  {"status":"UP"}
localhost:8083  →  {"status":"UP"}
localhost:8084  →  {"status":"UP"}
```

---

## Test 2 — Inventory check: item in stock

```bash
curl -s "http://localhost:8080/api/inventory/check?skuCode=SKU-LAPTOP-001&quantity=2"
```

**Expected (200 OK):**
```json
{
  "skuCode": "SKU-LAPTOP-001",
  "inStock": true,
  "availableQuantity": 50
}
```

---

## Test 3 — Inventory check: item out of stock

```bash
curl -s "http://localhost:8080/api/inventory/check?skuCode=SKU-EMPTY-003&quantity=1"
```

**Expected (200 OK):**
```json
{
  "skuCode": "SKU-EMPTY-003",
  "inStock": false,
  "availableQuantity": 0
}
```

---

## Test 4 — Place an order (happy path)

```bash
curl -s -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{
    "skuCode": "SKU-LAPTOP-001",
    "quantity": 2,
    "price": 999.99,
    "customerEmail": "alice@example.com",
    "customerPhone": "+91-9876543210"
  }'
```

**Expected (201 Created):**
```json
{
  "id": 1,
  "orderNumber": "5a4af749-0e5a-49e5-bc7a-34dc52e540ec",
  "skuCode": "SKU-LAPTOP-001",
  "quantity": 2,
  "price": 999.99,
  "status": "PLACED",
  "createdAt": "2026-02-21T12:27:51.410159"
}
```

**What happens internally:**
1. Order-service calls inventory-service via Feign → stock confirmed
2. Order entity persisted to `order_db`
3. `ORDER_PLACED` Kafka event published
4. Payment-service consumer receives event → `Payment` persisted to `payment_db`
5. Notification-service consumer receives event → async email + SMS dispatched (CompletableFuture)

---

## Test 5 — Place an order: out of stock (409 Conflict)

```bash
curl -s -w "\nHTTP Status: %{http_code}" \
  -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{
    "skuCode": "SKU-EMPTY-003",
    "quantity": 1,
    "price": 10.00,
    "customerEmail": "bob@example.com",
    "customerPhone": "+91-9123456789"
  }'
```

**Expected:**
```json
{
  "type": "about:blank",
  "title": "Insufficient Stock",
  "status": 409,
  "detail": "Insufficient stock for SKU: SKU-EMPTY-003",
  "instance": "/api/orders"
}
HTTP Status: 409
```

---

## Test 6 — Verify Kafka async flow: payment record created

After placing an order in Test 4, verify payment-service consumed the Kafka event:

```bash
docker exec payment-db psql -U postgres -d payment_db \
  -c "SELECT id, order_id, sku_code, quantity, status, customer_email, created_at FROM payments;"
```

**Expected:**
```
 id | order_id |    sku_code    | quantity |  status   |  customer_email   |         created_at
----+----------+----------------+----------+-----------+-------------------+----------------------------
  1 |        1 | SKU-LAPTOP-001 |        2 | PROCESSED | alice@example.com | 2026-02-21 12:27:53.891135
```

---

## Test 7 — Verify order persistence in DB

```bash
docker exec order-db psql -U postgres -d order_db \
  -c "SELECT id, order_number, sku_code, quantity, price, status, customer_email FROM orders;"
```

**Expected:**
```
 id |             order_number             |    sku_code    | quantity | price  | status |   customer_email
----+--------------------------------------+----------------+----------+--------+--------+---------------------
  1 | 5a4af749-0e5a-49e5-bc7a-34dc52e540ec | SKU-LAPTOP-001 |        2 | 999.99 | PLACED | alice@example.com
```

---

## Test 8 — Redis cache verification

Make the same inventory call twice and confirm the second is served from cache (no DB query logged):

```bash
# First call — cache MISS, hits DB
curl -s "http://localhost:8082/api/inventory/check?skuCode=SKU-LAPTOP-001&quantity=2"

# Second call — cache HIT, no DB round-trip
curl -s "http://localhost:8082/api/inventory/check?skuCode=SKU-LAPTOP-001&quantity=2"
```

Verify Redis key directly:
```bash
docker exec redis redis-cli KEYS "inventory*"
# Returns: "inventory::SKU-LAPTOP-001-2"

docker exec redis redis-cli GET "inventory::SKU-LAPTOP-001-2"
# Returns JSON blob of InventoryResponse
```

---

## Test 9 — Circuit breaker fallback (inventory-service down)

```bash
# 1. Stop inventory-service (Ctrl+C in its terminal, or kill the process)
pkill -f "inventory-service.*SNAPSHOT.jar"

# 2. Try to place an order — circuit breaker fires, fallback returns 409
curl -s -w "\nHTTP Status: %{http_code}" \
  -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{
    "skuCode": "SKU-LAPTOP-001",
    "quantity": 1,
    "price": 100.00,
    "customerEmail": "test@test.com",
    "customerPhone": "+91-0000"
  }'
```

**Expected:**
```json
{
  "title": "Insufficient Stock",
  "status": 409,
  "detail": "Inventory service unavailable; cannot confirm stock for SKU: SKU-LAPTOP-001"
}
HTTP Status: 409
```

**How it works:**
- `@CircuitBreaker(name="inventoryService", fallbackMethod="inventoryFallback")` on `OrderService.placeOrder()`
- Resilience4j intercepts the `ConnectException` and invokes `inventoryFallback()`
- Fallback throws `InsufficientStockException` → `GlobalExceptionHandler` → 409

```bash
# 3. Restart inventory-service to restore normal operation
java -jar inventory-service/target/inventory-service-1.0.0-SNAPSHOT.jar &
```

---

## Test 10 — Gateway Retry filter

The gateway is configured to retry GET requests up to 3 times on `BAD_GATEWAY` or `SERVICE_UNAVAILABLE`. Verify the config:

```bash
curl -s http://localhost:8080/actuator/gateway/routes | python3 -m json.tool | grep -A5 "retry"
```

---

## Test 11 — Distributed tracing in Zipkin

1. Place an order:
   ```bash
   curl -s -X POST http://localhost:8080/api/orders \
     -H "Content-Type: application/json" \
     -d '{"skuCode":"SKU-PHONE-002","quantity":1,"price":499.00,"customerEmail":"x@x.com","customerPhone":"000"}'
   ```

2. Open Zipkin: `http://localhost:9411`

3. Click **Run Query** → find a trace spanning:
   - `api-gateway` → `order-service` → `inventory-service` (Feign call)

4. Each log line also contains trace/span IDs:
   ```
   INFO [order-service,<traceId>,<spanId>] ...
   ```

---

## Test 12 — Optimistic locking on Inventory

Simulate two concurrent stock reductions for the same SKU:

```bash
# Fire two simultaneous requests
curl -s -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"skuCode":"SKU-PHONE-002","quantity":3,"price":499.00,"customerEmail":"a@x.com","customerPhone":"111"}' &

curl -s -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"skuCode":"SKU-PHONE-002","quantity":3,"price":499.00,"customerEmail":"b@x.com","customerPhone":"222"}' &

wait
```

**Expected:** Both requests attempt to reduce stock. The `@Version` field on `Inventory` causes one to receive `ObjectOptimisticLockingFailureException`, which `@Retryable(maxAttempts=3)` retries automatically. At most one succeeds (total qty 5 → 3 after first, 0 would fail stock check for second).

---

## Quick Reference: All curl commands

```bash
# Health
curl http://localhost:8080/actuator/health

# Inventory
curl "http://localhost:8080/api/inventory/check?skuCode=SKU-LAPTOP-001&quantity=1"

# Place order (success)
curl -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"skuCode":"SKU-LAPTOP-001","quantity":1,"price":999.99,"customerEmail":"test@test.com","customerPhone":"000"}'

# Place order (out-of-stock)
curl -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"skuCode":"SKU-EMPTY-003","quantity":1,"price":1.00,"customerEmail":"test@test.com","customerPhone":"000"}'

# DB checks
docker exec order-db     psql -U postgres -d order_db     -c "SELECT * FROM orders;"
docker exec inventory-db psql -U postgres -d inventory_db -c "SELECT * FROM inventory;"
docker exec payment-db   psql -U postgres -d payment_db   -c "SELECT * FROM payments;"

# Redis
docker exec redis redis-cli KEYS "*"
docker exec redis redis-cli FLUSHALL  # clear cache
```
