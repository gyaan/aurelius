package com.ecommerce.inventoryservice.service;

import com.ecommerce.inventoryservice.dto.InventoryResponse;
import com.ecommerce.inventoryservice.entity.Inventory;
import com.ecommerce.inventoryservice.exception.OutOfStockException;
import com.ecommerce.inventoryservice.repository.InventoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryService {

    private final InventoryRepository inventoryRepository;

    @Cacheable(value = "inventory", key = "#skuCode + '-' + #quantity")
    @Transactional(readOnly = true)
    public InventoryResponse checkStock(String skuCode, Integer quantity) {
        log.info("Checking stock: skuCode={}, quantity={}", skuCode, quantity);
        return inventoryRepository.findBySkuCode(skuCode)
                .map(inv -> InventoryResponse.builder()
                        .skuCode(skuCode)
                        .inStock(inv.getQuantity() >= quantity)
                        .availableQuantity(inv.getQuantity())
                        .build())
                .orElseThrow(() -> new OutOfStockException("SKU not found: " + skuCode));
    }

    /**
     * Reduces stock with optimistic locking. @Retryable handles concurrent
     * update conflicts (ObjectOptimisticLockingFailureException) up to 3 times.
     */
    @Retryable(retryFor = ObjectOptimisticLockingFailureException.class, maxAttempts = 3)
    @CacheEvict(value = "inventory", allEntries = true)
    @Transactional
    public void reduceStock(String skuCode, Integer quantity) {
        Inventory inventory = inventoryRepository.findBySkuCode(skuCode)
                .orElseThrow(() -> new OutOfStockException("SKU not found: " + skuCode));

        if (inventory.getQuantity() < quantity) {
            throw new OutOfStockException("Insufficient stock for SKU: " + skuCode);
        }

        inventory.setQuantity(inventory.getQuantity() - quantity);
        inventoryRepository.save(inventory);
        log.info("Stock reduced: skuCode={}, remaining={}", skuCode, inventory.getQuantity());
    }
}
