package com.example.paymentlab.payment.gateway;

import com.example.paymentlab.payment.domain.PaymentStatus;

public enum PaymentGatewayErrorCode {

	PG_DECLINED(422, PaymentStatus.DECLINED),
	PG_CONNECTION_FAILED(503, PaymentStatus.FAILED),
	PG_READ_TIMEOUT(504, PaymentStatus.UNKNOWN),
	PG_COMMUNICATION_ERROR(502, PaymentStatus.UNKNOWN);

	private final int httpStatus;
	private final PaymentStatus paymentStatus;

	PaymentGatewayErrorCode(int httpStatus, PaymentStatus paymentStatus) {
		this.httpStatus = httpStatus;
		this.paymentStatus = paymentStatus;
	}

	public int httpStatus() {
		return httpStatus;
	}

	public PaymentStatus paymentStatus() {
		return paymentStatus;
	}

	public String code() {
		return name();
	}
}
