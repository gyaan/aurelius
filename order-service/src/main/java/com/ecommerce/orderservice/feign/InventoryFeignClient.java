package com.ecommerce.orderservice.feign;

import com.ecommerce.orderservice.dto.InventoryResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(
        name = "inventory-service",
        url = "${services.inventory.url}",
        fallback = InventoryFeignFallback.class
)
public interface InventoryFeignClient {

    @GetMapping("/api/inventory/check")
    InventoryResponse checkStock(@RequestParam String skuCode, @RequestParam Integer quantity);
}
