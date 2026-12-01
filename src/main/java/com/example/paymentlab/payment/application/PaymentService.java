package com.example.paymentlab.payment.application;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import com.example.paymentlab.payment.api.PaymentDetailResponse;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.api.PaymentResponse;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGatewayErrorCode;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import com.example.paymentlab.payment.repository.OutboxRepository;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentService {

	private static final String PG_UNIQUE_VIOLATION_SQL_STATE = "23505";
	private static final String ORDER_ID_UNIQUE_CONSTRAINT = "uq_payments_order_id";

	private final OutboxRepository outboxRepository;
	private final Clock clock;
	private final PaymentRepository paymentRepository;
	private final TransactionTemplate transactionTemplate;

	public PaymentService(
			OutboxRepository outboxRepository,
			Clock clock,
			PaymentRepository paymentRepository,
			TransactionTemplate transactionTemplate
	) {
		this.outboxRepository = outboxRepository;
		this.clock = clock;
		this.paymentRepository = paymentRepository;
		this.transactionTemplate = transactionTemplate;
	}

	@Transactional(propagation = Propagation.NEVER)
	public PaymentResponse pay(PaymentRequest request) {
		String key = UUID.randomUUID().toString();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				Instant now = clock.instant();
				Payment payment = paymentRepository.saveAndFlush(
						Payment.pending(request.orderId(), request.amount(), key, now));
				outboxRepository.insertReady(payment, now);
			});
		}
		catch (DataIntegrityViolationException ex) {
			if (!isDuplicateOrderIdViolation(ex)) {
				throw ex;
			}
			return handleDuplicateOrder(request, ex);
		}
		return new PaymentResponse(request.orderId(), PaymentStatus.PENDING);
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
			case PENDING, APPROVED -> new PaymentResponse(request.orderId(), existing.getStatus());
			case DECLINED -> throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_DECLINED,
					"결제사가 승인을 거절했습니다.",
					null
			);
			case UNKNOWN, FAILED -> throw new PaymentConflictException(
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
