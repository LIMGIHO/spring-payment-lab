package com.example.paymentlab.payment.gateway;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.PaymentStatus;

public interface PaymentGateway {

	PaymentStatus approve(PaymentRequest request);
}
