package com.example.paymentlab.payment.api;

import java.time.Instant;

import com.example.paymentlab.payment.domain.PaymentStatus;

public record PaymentDetailResponse(
		String orderId,
		long amount,
		PaymentStatus status,
		Instant createdAt,
		Instant updatedAt
) {
}
