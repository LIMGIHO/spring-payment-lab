package com.example.paymentlab.payment.application;

public class PaymentNotFoundException extends RuntimeException {

	private final String orderId;

	public PaymentNotFoundException(String orderId, String message) {
		super(message);
		this.orderId = orderId;
	}

	public String getOrderId() {
		return orderId;
	}
}
