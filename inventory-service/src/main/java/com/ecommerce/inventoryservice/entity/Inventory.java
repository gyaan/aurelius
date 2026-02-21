package com.ecommerce.inventoryservice.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "inventory")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Inventory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false)
    private String skuCode;

    private Integer quantity;

    /**
     * @Version enables JPA optimistic locking.
     * On concurrent updates, throws ObjectOptimisticLockingFailureException,
     * which is retried by @Retryable in InventoryService.
     */
    @Version
    private Long version;
}
