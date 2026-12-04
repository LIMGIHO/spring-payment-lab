package com.example.paymentlab.bench;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.api.PaymentResponse;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.gateway.PaymentGatewayErrorCode;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("bench")
public class BenchPaymentService {

	private final PaymentRepository payments;
	private final PaymentGateway gateway;
	private final TransactionTemplate transactions;
	private final JdbcClient jdbc;
	private final Clock clock;

	public BenchPaymentService(PaymentRepository payments, PaymentGateway gateway,
			TransactionTemplate transactions, JdbcClient jdbc, Clock clock) {
		this.payments = payments;
		this.gateway = gateway;
		this.transactions = transactions;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	@Transactional
	public PaymentResponse txInside(PaymentRequest request) {
		Payment payment = savePending(request);
		PaymentStatus result = approve(request, payment.getIdempotencyKey());
		payment.markResult(result, clock.instant());
		return new PaymentResponse(request.orderId(), result);
	}

	@Transactional(propagation = Propagation.NEVER)
	public PaymentResponse txOutside(PaymentRequest request) {
		Payment pending = transactions.execute(status -> savePending(request));
		PaymentStatus result = approve(request, pending.getIdempotencyKey());
		transactions.executeWithoutResult(status -> payments.findById(pending.getId())
				.orElseThrow().markResult(result, clock.instant()));
		return new PaymentResponse(request.orderId(), result);
	}

	public void prepareProbe() {
		jdbc.sql("""
				INSERT INTO payments (order_id, amount, idempotency_key, status, created_at, updated_at)
				VALUES ('probe-order', 15000, :key, 'APPROVED', :now, :now)
				ON CONFLICT (order_id) DO NOTHING
				""")
				.param("key", UUID.randomUUID().toString())
				.param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
				.update();
	}

	private Payment savePending(PaymentRequest request) {
		return payments.saveAndFlush(Payment.pending(request.orderId(), request.amount(),
				UUID.randomUUID().toString(), clock.instant()));
	}

	private PaymentStatus approve(PaymentRequest request, String key) {
		try {
			return gateway.approve(request, key);
		}
		catch (PaymentGatewayException ex) {
			if (ex.getErrorCode() == PaymentGatewayErrorCode.PG_DECLINED) {
				return PaymentStatus.DECLINED;
			}
			throw ex;
		}
	}
}
