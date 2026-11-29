package com.example.paymentlab.payment.application;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import com.example.paymentlab.payment.api.PaymentDetailResponse;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.api.PaymentResponse;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.gateway.PaymentGatewayErrorCode;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentService {

	private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
	private static final String PG_UNIQUE_VIOLATION_SQL_STATE = "23505";
	private static final String ORDER_ID_UNIQUE_CONSTRAINT = "uq_payments_order_id";

	private final PaymentGateway paymentGateway;
	private final PaymentRepository paymentRepository;
	private final TransactionTemplate transactionTemplate;

	public PaymentService(
			PaymentGateway paymentGateway,
			PaymentRepository paymentRepository,
			TransactionTemplate transactionTemplate
	) {
		this.paymentGateway = paymentGateway;
		this.paymentRepository = paymentRepository;
		this.transactionTemplate = transactionTemplate;
	}

	@Transactional(propagation = Propagation.NEVER)
	public PaymentResponse pay(PaymentRequest request) {
		Long paymentId;
		try {
			paymentId = reservePending(request);
		}
		catch (DataIntegrityViolationException ex) {
			if (!isDuplicateOrderIdViolation(ex)) {
				throw ex;
			}
			return handleDuplicateOrder(request, ex);
		}

		PaymentStatus resultStatus;
		PaymentGatewayException gatewayException = null;

		log.info("PG call start orderId={} amount={}", request.orderId(), request.amount());
		long startNanos = System.nanoTime();
		String outcome = "ERROR";
		String cause = null;
		try {
			resultStatus = paymentGateway.approve(request);
			outcome = resultStatus.name();
		}
		catch (PaymentGatewayException e) {
			gatewayException = e;
			resultStatus = e.getStatus();
			outcome = e.getStatus().name() + "(" + e.getCode() + ")";
			cause = e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName();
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

		try {
			updatePaymentResult(paymentId, resultStatus);
		}
		catch (RuntimeException e) {
			log.error("Failed to persist payment result orderId={} paymentId={} resultStatus={}",
					request.orderId(), paymentId, resultStatus, e);
			throw new PaymentPersistenceException(request.orderId(), "결제 결과를 DB에 저장하지 못했습니다.", e);
		}

		if (gatewayException != null) {
			throw gatewayException;
		}
		return new PaymentResponse(request.orderId(), resultStatus);
	}

	@Transactional(readOnly = true)
	public PaymentDetailResponse getPayment(String orderId) {
		Payment payment = paymentRepository.findByOrderId(orderId)
				.orElseThrow(() -> new PaymentNotFoundException(orderId, "결제 내역을 찾을 수 없습니다."));
		return new PaymentDetailResponse(
				payment.getOrderId(),
				payment.getAmount(),
				payment.getStatus(),
				payment.getCreatedAt(),
				payment.getUpdatedAt()
		);
	}

	private Long reservePending(PaymentRequest request) {
		return transactionTemplate.execute(status -> {
			Payment payment = Payment.pending(request.orderId(), request.amount(), Instant.now());
			return paymentRepository.saveAndFlush(payment).getId();
		});
	}

	private void updatePaymentResult(Long paymentId, PaymentStatus resultStatus) {
		transactionTemplate.executeWithoutResult(status -> {
			Payment payment = paymentRepository.findById(paymentId).orElseThrow();
			payment.markResult(resultStatus, Instant.now());
			paymentRepository.saveAndFlush(payment);
		});
	}

	private PaymentResponse handleDuplicateOrder(PaymentRequest request, DataIntegrityViolationException originalEx) {
		Payment existing = paymentRepository.findByOrderId(request.orderId())
				.orElseThrow(() -> originalEx);

		if (existing.getAmount() != request.amount()) {
			throw new PaymentConflictException(
					request.orderId(),
					existing.getStatus(),
					"IDEMPOTENCY_AMOUNT_MISMATCH",
					"동일한 orderId에 다른 금액으로 요청할 수 없습니다."
			);
		}

		return switch (existing.getStatus()) {
			case APPROVED -> new PaymentResponse(request.orderId(), PaymentStatus.APPROVED);
			case DECLINED -> throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_DECLINED,
					"결제사가 승인을 거절했습니다.",
					null
			);
			case PENDING, UNKNOWN, FAILED -> throw new PaymentConflictException(
					request.orderId(),
					existing.getStatus(),
					"PAYMENT_NOT_RETRYABLE",
					"재시도할 수 없는 결제 상태입니다."
			);
		};
	}

	private boolean isDuplicateOrderIdViolation(Throwable ex) {
		Throwable current = ex;
		while (current != null) {
			if (current instanceof ConstraintViolationException cve) {
				return PG_UNIQUE_VIOLATION_SQL_STATE.equals(cve.getSQLState())
						&& ORDER_ID_UNIQUE_CONSTRAINT.equalsIgnoreCase(cve.getConstraintName());
			}
			current = current.getCause();
		}
		return false;
	}
}
