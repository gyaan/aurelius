package com.ecommerce.paymentservice.service;

import com.ecommerce.paymentservice.entity.Payment;
import com.ecommerce.paymentservice.event.OrderPlacedEvent;
import com.ecommerce.paymentservice.exception.PaymentProcessingException;
import com.ecommerce.paymentservice.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class PaymentService {

    private final PaymentRepository paymentRepository;

    public void processPayment(OrderPlacedEvent event) {
        log.info("Processing payment for orderId={}", event.getOrderId());
        try {
            // TODO: integrate real payment gateway (Stripe, PayPal, etc.)
            Payment payment = Payment.builder()
                    .orderId(event.getOrderId())
                    .skuCode(event.getSkuCode())
                    .quantity(event.getQuantity())
                    .customerEmail(event.getCustomerEmail())
                    .status("PROCESSED")
                    .build();

            paymentRepository.save(payment);
            log.info("Payment persisted for orderId={}", event.getOrderId());
        } catch (Exception e) {
            log.error("Payment failed for orderId={}", event.getOrderId(), e);
            throw new PaymentProcessingException(
                    "Payment failed for orderId: " + event.getOrderId(), e);
        }
    }
}
