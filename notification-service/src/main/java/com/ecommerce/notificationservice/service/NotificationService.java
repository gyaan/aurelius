package com.ecommerce.notificationservice.service;

import com.ecommerce.notificationservice.event.OrderPlacedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationService {

    /**
     * Dispatches email and SMS in parallel via the async executor defined in
     * AsyncConfig, then waits for both to complete before returning.
     */
    public void sendNotifications(OrderPlacedEvent event) {
        CompletableFuture<Void> emailFuture = sendEmailAsync(event);
        CompletableFuture<Void> smsFuture = sendSmsAsync(event);
        CompletableFuture.allOf(emailFuture, smsFuture).join();
        log.info("All notifications dispatched for orderId={}", event.getOrderId());
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> sendEmailAsync(OrderPlacedEvent event) {
        log.info("Sending email to {} for orderId={}", event.getCustomerEmail(), event.getOrderId());
        // TODO: integrate email provider (SendGrid, SES, etc.)
        return CompletableFuture.completedFuture(null);
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> sendSmsAsync(OrderPlacedEvent event) {
        log.info("Sending SMS to {} for orderId={}", event.getCustomerPhone(), event.getOrderId());
        // TODO: integrate SMS provider (Twilio, SNS, etc.)
        return CompletableFuture.completedFuture(null);
    }
}
