package com.example.paymentlab.payment.api;

import com.example.paymentlab.payment.domain.PaymentStatus;

public record PaymentErrorResponse(
		String orderId,
		PaymentStatus status,
		String code,
		String message
) {
}
