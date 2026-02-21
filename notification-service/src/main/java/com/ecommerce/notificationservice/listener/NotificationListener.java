package com.ecommerce.notificationservice.listener;

import com.ecommerce.notificationservice.event.OrderPlacedEvent;
import com.ecommerce.notificationservice.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class NotificationListener {

    private final NotificationService notificationService;

    @KafkaListener(topics = "ORDER_PLACED", groupId = "notification-consumer-group")
    public void handleOrderPlaced(OrderPlacedEvent event) {
        log.info("Notification listener received orderId={}", event.getOrderId());
        notificationService.sendNotifications(event);
    }
}
