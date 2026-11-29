package com.example.paymentlab.payment.application;

import com.example.paymentlab.payment.domain.PaymentStatus;

public class PaymentConflictException extends RuntimeException {

	private final String orderId;
	private final PaymentStatus existingStatus;
	private final String code;

	public PaymentConflictException(String orderId, PaymentStatus existingStatus, String code, String message) {
		super(message);
		this.orderId = orderId;
		this.existingStatus = existingStatus;
		this.code = code;
	}

	public String getOrderId() {
		return orderId;
	}

	public PaymentStatus getExistingStatus() {
		return existingStatus;
	}

	public String getCode() {
		return code;
	}
}
