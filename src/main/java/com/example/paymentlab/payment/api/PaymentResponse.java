package com.example.paymentlab.payment.api;

import com.example.paymentlab.payment.domain.PaymentStatus;

public record PaymentResponse(String orderId, PaymentStatus status) {
}
