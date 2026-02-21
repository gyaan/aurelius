package com.ecommerce.paymentservice.listener;

import com.ecommerce.paymentservice.event.OrderPlacedEvent;
import com.ecommerce.paymentservice.service.PaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class OrderEventListener {

    private final PaymentService paymentService;

    /**
     * @RetryableTopic creates retry topics automatically (attempts = 4 means
     * 1 original + 3 retries). On final failure the message lands in the DLT.
     */
    @RetryableTopic(attempts = "4", autoCreateTopics = "true")
    @KafkaListener(topics = "ORDER_PLACED", groupId = "payment-consumer-group")
    public void handleOrderPlaced(OrderPlacedEvent event) {
        log.info("Payment listener received orderId={}", event.getOrderId());
        paymentService.processPayment(event);
    }

    @DltHandler
    public void handleDlt(
            OrderPlacedEvent event,
            @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
        log.error("DLT handler invoked: topic={}, orderId={}", topic, event.getOrderId());
        // TODO: persist failure, alert ops team, trigger manual review
    }
}
