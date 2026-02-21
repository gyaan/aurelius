package com.ecommerce.orderservice.feign;

import com.ecommerce.orderservice.dto.InventoryResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class InventoryFeignFallback implements InventoryFeignClient {

    @Override
    public InventoryResponse checkStock(String skuCode, Integer quantity) {
        log.warn("Fallback triggered for inventory check: skuCode={}, quantity={}", skuCode, quantity);
        return InventoryResponse.builder()
                .skuCode(skuCode)
                .inStock(false)
                .availableQuantity(0)
                .build();
    }
}
