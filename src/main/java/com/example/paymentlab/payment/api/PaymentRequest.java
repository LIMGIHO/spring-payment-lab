package com.example.paymentlab.payment.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record PaymentRequest(
		@NotBlank(message = "orderId는 비어 있을 수 없습니다.")
		@Size(max = 100, message = "orderId는 100자를 초과할 수 없습니다.")
		String orderId,
		@Positive(message = "amount는 0보다 커야 합니다.")
		long amount
) {
}
