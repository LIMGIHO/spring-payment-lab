package com.example.paymentlab.payment.application;

public class PaymentPersistenceException extends RuntimeException {

	private final String orderId;

	public PaymentPersistenceException(String orderId, String message, Throwable cause) {
		super(message, cause);
		this.orderId = orderId;
	}

	public String getOrderId() {
		return orderId;
	}
}
