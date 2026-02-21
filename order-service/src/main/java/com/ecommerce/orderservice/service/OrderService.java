package com.ecommerce.orderservice.service;

import com.ecommerce.orderservice.dto.InventoryResponse;
import com.ecommerce.orderservice.dto.OrderRequest;
import com.ecommerce.orderservice.dto.OrderResponse;
import com.ecommerce.orderservice.entity.Order;
import com.ecommerce.orderservice.event.OrderPlacedEvent;
import com.ecommerce.orderservice.exception.InsufficientStockException;
import com.ecommerce.orderservice.feign.InventoryFeignClient;
import com.ecommerce.orderservice.repository.OrderRepository;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class OrderService {

    private final OrderRepository orderRepository;
    private final InventoryFeignClient inventoryFeignClient;
    private final KafkaTemplate<String, OrderPlacedEvent> kafkaTemplate;

    @CircuitBreaker(name = "inventoryService", fallbackMethod = "inventoryFallback")
    public OrderResponse placeOrder(OrderRequest request) {
        InventoryResponse inventory = inventoryFeignClient.checkStock(
                request.getSkuCode(), request.getQuantity());

        if (!inventory.isInStock()) {
            throw new InsufficientStockException(
                    "Insufficient stock for SKU: " + request.getSkuCode());
        }

        Order order = Order.builder()
                .orderNumber(UUID.randomUUID().toString())
                .skuCode(request.getSkuCode())
                .quantity(request.getQuantity())
                .price(request.getPrice())
                .customerEmail(request.getCustomerEmail())
                .customerPhone(request.getCustomerPhone())
                .status("PLACED")
                .build();

        Order saved = orderRepository.save(order);
        log.info("Order placed: orderNumber={}", saved.getOrderNumber());

        OrderPlacedEvent event = OrderPlacedEvent.builder()
                .orderId(saved.getId())
                .skuCode(saved.getSkuCode())
                .quantity(saved.getQuantity())
                .customerEmail(saved.getCustomerEmail())
                .customerPhone(saved.getCustomerPhone())
                .build();

        kafkaTemplate.send("ORDER_PLACED", event);
        log.info("OrderPlacedEvent sent for orderId={}", saved.getId());

        return toResponse(saved);
    }

    // Circuit breaker fallback — inventory unreachable
    public OrderResponse inventoryFallback(OrderRequest request, Throwable t) {
        log.warn("Inventory circuit breaker fallback triggered for SKU={}: {}", request.getSkuCode(), t.getMessage());
        throw new InsufficientStockException(
                "Inventory service unavailable; cannot confirm stock for SKU: " + request.getSkuCode());
    }

    private OrderResponse toResponse(Order order) {
        return OrderResponse.builder()
                .id(order.getId())
                .orderNumber(order.getOrderNumber())
                .skuCode(order.getSkuCode())
                .quantity(order.getQuantity())
                .price(order.getPrice())
                .status(order.getStatus())
                .createdAt(order.getCreatedAt())
                .build();
    }
}
