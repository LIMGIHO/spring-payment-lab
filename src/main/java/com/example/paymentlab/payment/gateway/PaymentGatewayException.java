package com.example.paymentlab.payment.gateway;

import com.example.paymentlab.payment.domain.PaymentStatus;

public class PaymentGatewayException extends RuntimeException {

	private final String orderId;
	private final PaymentGatewayErrorCode errorCode;

	public PaymentGatewayException(
			String orderId,
			PaymentGatewayErrorCode errorCode,
			String message,
			Throwable cause
	) {
		super(message, cause);
		this.orderId = orderId;
		this.errorCode = errorCode;
	}

	public String getOrderId() {
		return orderId;
	}

	public PaymentGatewayErrorCode getErrorCode() {
		return errorCode;
	}

	public int getHttpStatus() {
		return errorCode.httpStatus();
	}

	public PaymentStatus getStatus() {
		return errorCode.paymentStatus();
	}

	public String getCode() {
		return errorCode.code();
	}
}
