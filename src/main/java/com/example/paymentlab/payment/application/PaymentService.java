package com.example.paymentlab.payment.application;

import java.util.concurrent.TimeUnit;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.api.PaymentResponse;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

	private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

	private final PaymentGateway paymentGateway;

	public PaymentService(PaymentGateway paymentGateway) {
		this.paymentGateway = paymentGateway;
	}

	public PaymentResponse pay(PaymentRequest request) {
		log.info("PG call start orderId={} amount={}", request.orderId(), request.amount());
		long startNanos = System.nanoTime();
		String outcome = "ERROR";
		String cause = null;
		try {
			PaymentStatus status = paymentGateway.approve(request);
			outcome = status.name();
			return new PaymentResponse(request.orderId(), status);
		}
		catch (PaymentGatewayException e) {
			outcome = e.getStatus().name() + "(" + e.getCode() + ")";
			cause = e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName();
			throw e;
		}
		catch (RuntimeException e) {
			cause = e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName();
			throw e;
		}
		finally {
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
			if (cause != null) {
				log.info("PG call end orderId={} outcome={} cause={} elapsedMs={}",
						request.orderId(), outcome, cause, elapsedMs);
			}
			else {
				log.info("PG call end orderId={} outcome={} elapsedMs={}",
						request.orderId(), outcome, elapsedMs);
			}
		}
	}
}
